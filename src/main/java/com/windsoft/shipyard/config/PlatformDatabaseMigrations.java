package com.windsoft.shipyard.config;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 验证平台 SQLite 迁移清单并按版本事务性执行
 */
public final class PlatformDatabaseMigrations {
    private static final String DIRECTORY = "db/";
    private static final String MANIFEST = "platform-migrations.sha256";
    private static final String PACKAGE_ROOT = "BOOT-INF/classes/";
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final int MAX_SQL_BYTES = 2 * 1024 * 1024;
    private static final int MAX_TOTAL_SQL_BYTES = 16 * 1024 * 1024;
    private static final Pattern ENTRY = Pattern.compile("([a-f0-9]{64}) +V([0-9]{4})__[a-z0-9_]+\\.sql");
    private static final Pattern STATEMENT = Pattern.compile(
            "(?is)^(?:CREATE\\s+(?:TABLE|VIEW|(?:UNIQUE\\s+)?INDEX)|ALTER\\s+TABLE|DROP\\s+(?:TABLE|VIEW|INDEX)"
                    + "|INSERT|UPDATE|DELETE)\\b");
    private final List<Migration> migrations;

    private PlatformDatabaseMigrations(List<Migration> migrations) {
        this.migrations = migrations;
    }

    /**
     * 从当前应用资源读取并验证完整迁移清单。
     *
     * @return 校验后的迁移计划
     * @throws IOException 资源缺失、版本断号或校验和不符
     */
    public static PlatformDatabaseMigrations bundled() throws IOException {
        Set<String> files = new HashSet<>();
        for (Resource resource : new PathMatchingResourcePatternResolver().getResources("classpath:db/V*.sql")) {
            files.add(resource.getFilename());
        }
        return read(name -> PlatformDatabaseMigrations.class.getResourceAsStream("/" + DIRECTORY + name), files);
    }

    /**
     * 读取候选 JAR 内的迁移计划，校验每项 SQL 的 SHA-256。
     *
     * @param jarPath 待升级平台 JAR
     * @return 校验后的迁移计划
     * @throws IOException 制品缺少清单资源或清单不合法
     */
    public static PlatformDatabaseMigrations fromJar(Path jarPath) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            String root = PACKAGE_ROOT + DIRECTORY;
            Set<String> files = new HashSet<>();
            jar.stream().map(JarEntry::getName)
                    .filter(name -> name.startsWith(root + "V") && name.endsWith(".sql"))
                    .map(name -> name.substring(root.length()))
                    .filter(name -> !name.contains("/"))
                    .forEach(files::add);
            return read(name -> {
                JarEntry entry = jar.getJarEntry(root + name);
                return entry == null ? null : jar.getInputStream(entry);
            }, files);
        }
    }

    /**
     * 核对候选版本完整保留已发布的脚本前缀。
     *
     * @param previous 当前 JAR 的迁移计划
     * @throws IllegalArgumentException 候选计划降级或改写已发脚本
     */
    public void requireCompatibleWith(PlatformDatabaseMigrations previous) {
        if (migrations.size() < previous.migrations.size()) {
            throw new IllegalArgumentException("平台 JAR 的数据库版本低于当前版本");
        }
        for (int index = 0; index < previous.migrations.size(); index++) {
            Migration earlier = previous.migrations.get(index);
            Migration candidate = migrations.get(index);
            if (!earlier.filename.equals(candidate.filename) || !earlier.digest.equals(candidate.digest)) {
                throw new IllegalArgumentException("平台 JAR 改写了已发布迁移脚本 " + earlier.filename);
            }
        }
    }

    /**
     * 在同一事务中执行所有遗漏脚本并写入 SQLite 的应用版本。
     *
     * @param connection 可独占事务的 SQLite 连接
     * @return 成功执行到的脚本名
     * @throws SQLException 数据库版本过新、脚本执行或完整性校验失败
     */
    public String apply(Connection connection) throws SQLException {
        if (!connection.getAutoCommit()) throw new SQLException("平台迁移需要独占事务");
        connection.setAutoCommit(false);
        boolean transactionEnded = false;
        try (Statement statement = connection.createStatement()) {
            int version = readVersion(statement);
            if (version < 0 || version > migrations.size()) {
                throw new SQLException("SQLite 版本 " + version + " 超出当前 JAR 支持的版本 " + migrations.size());
            }
            for (int index = version; index < migrations.size(); index++) {
                Migration migration = migrations.get(index);
                try {
                    if (index == 0) prepareLegacyColumns(statement);
                    for (String sql : migration.statements) {
                        statement.execute(sql);
                    }
                } catch (SQLException failure) {
                    throw new SQLException("平台数据库升级失败：" + migration.filename + "，" + failure.getMessage(), failure);
                }
            }
            if (version < migrations.size()) {
                requireIntegrity(statement);
                statement.execute("PRAGMA user_version = " + migrations.size());
            }
            connection.commit();
            transactionEnded = true;
            return migrations.get(migrations.size() - 1).filename;
        } catch (SQLException | RuntimeException failure) {
            try {
                connection.rollback();
                transactionEnded = true;
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        } finally {
            if (transactionEnded) connection.setAutoCommit(true);
        }
    }

    /**
     * 读取此 SQLite 最后成功提交的数据库版本。
     *
     * @param connection 平台 SQLite 连接
     * @return SQLite 应用版本，未登记的旧库为零
     * @throws SQLException 元数据无法读取
     */
    public static int currentVersion(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            return readVersion(statement);
        }
    }

    /**
     * 在备份或试跑库上检查 SQLite 数据库完整性。
     *
     * @param connection 待检查的 SQLite 连接
     * @throws SQLException 文件不完整或 SQLite 检查失败
     */
    public static void verifyIntegrity(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            requireIntegrity(statement);
        }
    }

    private static PlatformDatabaseMigrations read(ResourceLoader resources, Set<String> files) throws IOException {
        String manifest = new String(readBytes(resources, MANIFEST, MAX_MANIFEST_BYTES), StandardCharsets.UTF_8);
        List<Migration> result = new ArrayList<>();
        int bytesRead = 0;
        for (String line : manifest.split("\\R")) {
            String entry = line.trim();
            if (entry.isEmpty() || entry.startsWith("#")) continue;
            Matcher match = ENTRY.matcher(entry);
            if (!match.matches() || Integer.parseInt(match.group(2)) != result.size() + 1) {
                throw new IOException("平台数据库迁移清单版本不连续或格式无效：" + MANIFEST);
            }
            String digest = match.group(1);
            String filename = entry.substring(64).trim();
            byte[] bytes = readBytes(resources, filename, MAX_SQL_BYTES);
            files.remove(filename);
            bytesRead += bytes.length;
            if (bytesRead > MAX_TOTAL_SQL_BYTES || !sha256(bytes).equals(digest)) {
                throw new IOException("平台数据库迁移脚本超过容量或校验和不一致：" + filename);
            }
            List<String> statements = new ArrayList<>();
            try {
                ScriptUtils.splitSqlScript(new String(bytes, StandardCharsets.UTF_8), ';', statements);
            } catch (RuntimeException failure) {
                throw new IOException("平台数据库迁移脚本解析失败：" + filename, failure);
            }
            if (statements.isEmpty() || statements.stream().anyMatch(sql -> !STATEMENT.matcher(sql.trim()).find())) {
                throw new IOException("平台数据库迁移脚本包含不支持的语句：" + filename);
            }
            result.add(new Migration(filename, digest, statements));
        }
        if (result.isEmpty()) throw new IOException("平台数据库迁移清单为空：" + MANIFEST);
        if (!files.isEmpty()) throw new IOException("平台 JAR 有未列入清单的数据库迁移脚本：" + files);
        return new PlatformDatabaseMigrations(result);
    }

    private static byte[] readBytes(ResourceLoader resources, String name, int limit) throws IOException {
        try (InputStream input = resources.open(name)) {
            if (input == null) throw new IOException("平台 JAR 缺少数据库迁移资源：" + name);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int read; (read = input.read(buffer)) != -1;) {
                if (output.size() + read > limit) {
                    throw new IOException("平台数据库迁移资源过大：" + name);
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            StringBuilder hash = new StringBuilder(64);
            for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                hash.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            }
            return hash.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static int readVersion(Statement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery("PRAGMA user_version")) {
            if (!result.next()) throw new SQLException("SQLite 未返回数据库版本");
            return result.getInt(1);
        }
    }

    private static void requireIntegrity(Statement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery("PRAGMA quick_check")) {
            if (!result.next() || !"ok".equals(result.getString(1)) || result.next()) {
                throw new SQLException("SQLite quick_check 未通过");
            }
        }
    }

    private static void prepareLegacyColumns(Statement statement) throws SQLException {
        addLegacyColumn(statement, "uploaded_file", "config_id", "INTEGER");
        addLegacyColumn(statement, "deploy_config", "code", "TEXT");
        addLegacyColumn(statement, "deploy_config", "frontend_preserve_paths", "TEXT NOT NULL DEFAULT '[\"config.js\"]'");
    }

    private static void addLegacyColumn(Statement statement, String table, String column, String definition)
            throws SQLException {
        boolean tableExists = false;
        try (ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rows.next()) {
                tableExists = true;
                if (column.equalsIgnoreCase(rows.getString("name"))) return;
            }
        }
        if (tableExists) statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    private interface ResourceLoader {
        InputStream open(String name) throws IOException;
    }

    private static final class Migration {
        private final String filename;
        private final String digest;
        private final List<String> statements;

        private Migration(String filename, String digest, List<String> statements) {
            this.filename = filename;
            this.digest = digest;
            this.statements = statements;
        }
    }
}
