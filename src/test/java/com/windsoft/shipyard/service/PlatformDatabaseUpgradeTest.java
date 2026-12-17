package com.windsoft.shipyard.service;

import com.windsoft.shipyard.config.PlatformDatabaseMigrations;
import com.windsoft.shipyard.config.SqliteDataSourceConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.StreamUtils;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 验证平台 SQLite 在线备份、累计迁移、事务回滚和清单拒绝规则
 */
class PlatformDatabaseUpgradeTest {
    @TempDir
    Path directory;

    @Test
    void rehearsesCumulativeMigrationWithWalRowsLeavingLiveDatabaseAndBackupIntact() throws Exception {
        DataSource source = source();
        Path candidate = candidate("CREATE TABLE stage_three(id INTEGER PRIMARY KEY);",
                "INSERT INTO stage_three SELECT id FROM wal_sample;");
        PlatformDatabaseUpgrade upgrade = new PlatformDatabaseUpgrade(source);
        try (Connection live = source.getConnection(); Statement sql = live.createStatement()) {
            sql.execute("PRAGMA journal_mode = WAL");
            sql.execute("PRAGMA wal_autocheckpoint = 0");
            sql.execute("CREATE TABLE wal_sample(id INTEGER PRIMARY KEY)");
            sql.execute("INSERT INTO wal_sample VALUES (42)");
            assertThat(Files.size(directory.resolve("platform.sqlite-wal"))).isPositive();

            PlatformDatabaseUpgrade.Verification result = upgrade.rehearse(candidate);
            assertThat(result.getLastScript()).isEqualTo("V0005__test.sql");
            assertThat(result.getBackup()).isRegularFile();
            assertThat(PlatformDatabaseMigrations.currentVersion(live)).isEqualTo(3);
            assertThat(tableCount(sql, "stage_three")).isZero();
            try (Connection restored = DriverManager.getConnection("jdbc:sqlite:" + result.getBackup());
                 Statement backupSql = restored.createStatement()) {
                assertThat(PlatformDatabaseMigrations.currentVersion(restored)).isEqualTo(3);
                try (ResultSet rows = backupSql.executeQuery("SELECT id FROM wal_sample")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(42);
                }
                assertThat(tableCount(backupSql, "stage_three")).isZero();
            }
            PlatformDatabaseMigrations candidatePlan = PlatformDatabaseMigrations.fromJar(candidate);
            assertThat(candidatePlan.apply(live)).isEqualTo("V0005__test.sql");
            try (Connection reopened = source.getConnection(); Statement restored = reopened.createStatement()) {
                assertThat(PlatformDatabaseMigrations.currentVersion(reopened)).isEqualTo(5);
                assertThat(candidatePlan.apply(reopened)).isEqualTo("V0005__test.sql");
                try (ResultSet rows = restored.executeQuery("SELECT id FROM stage_three")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(42);
                    assertThat(rows.next()).isFalse();
                }
            }
        }
    }

    @Test
    void failedLaterScriptRollsBackEarlierPendingVersionsAndBlocksRehearsal() throws Exception {
        DataSource source = source();
        Path candidate = candidate("CREATE TABLE stage_three(id INTEGER PRIMARY KEY);",
                "INSERT INTO missing_table VALUES (42);");
        PlatformDatabaseMigrations plan = PlatformDatabaseMigrations.fromJar(candidate);
        try (Connection live = source.getConnection()) {
            assertThatThrownBy(() -> plan.apply(live)).isInstanceOf(SQLException.class).hasMessageContaining("V0005");
        }
        try (Connection live = source.getConnection(); Statement sql = live.createStatement()) {
            assertThat(PlatformDatabaseMigrations.currentVersion(live)).isEqualTo(3);
            assertThat(tableCount(sql, "stage_three")).isZero();
        }
        assertThatThrownBy(() -> new PlatformDatabaseUpgrade(source).rehearse(candidate)).hasMessageContaining("V0005");
        try (java.util.stream.Stream<Path> files = Files.list(directory.resolve(".platform-upgrade-backups"))) {
            assertThat(files.count()).isZero();
        }
    }

    @Test
    void rejectsMissingAlteredAndNonconsecutiveMigrationResources() throws Exception {
        PlatformDatabaseUpgrade upgrade = new PlatformDatabaseUpgrade(source());
        Map<String, byte[]> scripts = baseline();
        scripts.remove("V0003__artifact_build_source_and_runtime.sql");
        assertThatThrownBy(() -> upgrade.validatePlan(jar(scripts, manifest(scripts))))
                .hasMessageContaining("低于当前版本");

        Map<String, byte[]> altered = baseline();
        String before = manifest(altered);
        altered.put("V0001__platform_baseline.sql", "CREATE TABLE changed(id INT);".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> upgrade.validatePlan(jar(altered, before)))
                .hasMessageContaining("校验和不一致");
        assertThatThrownBy(() -> upgrade.validatePlan(jar(altered, manifest(altered))))
                .hasMessageContaining("改写了已发布迁移脚本");

        Map<String, byte[]> gap = baseline();
        String complete = manifest(gap);
        gap.put("V0005__gap.sql", "CREATE TABLE gap(id INT);".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> upgrade.validatePlan(jar(gap, complete)))
                .hasMessageContaining("未列入清单");
        assertThatThrownBy(() -> upgrade.validatePlan(jar(gap, manifest(gap))))
                .hasMessageContaining("版本不连续");
        assertThatThrownBy(() -> upgrade.validatePlan(jar(baseline(), null)))
                .hasMessageContaining("缺少数据库迁移资源");
        assertThatThrownBy(() -> upgrade.validatePlan(candidate("CREATE TABLE staged(id INT); COMMIT;")))
                .hasMessageContaining("不支持的语句");
    }

    private DataSource source() {
        return new SqliteDataSourceConfig().dataSource("jdbc:sqlite:" + directory.resolve("platform.sqlite"),
                "org.sqlite.JDBC", "", "", false);
    }

    private Path candidate(String... additions) throws Exception {
        Map<String, byte[]> scripts = baseline();
        for (int index = 0; index < additions.length; index++) {
            scripts.put(String.format("V%04d__test.sql", index + 4), additions[index].getBytes(StandardCharsets.UTF_8));
        }
        return jar(scripts, manifest(scripts));
    }

    private Map<String, byte[]> baseline() throws IOException {
        Map<String, byte[]> scripts = new LinkedHashMap<>();
        for (String filename : new String[]{"V0001__platform_baseline.sql", "V0002__service_sql_repository.sql",
                "V0003__artifact_build_source_and_runtime.sql"}) {
            try (InputStream stream = PlatformDatabaseMigrations.class.getResourceAsStream("/db/" + filename)) {
                scripts.put(filename, StreamUtils.copyToByteArray(stream));
            }
        }
        return scripts;
    }

    private String manifest(Map<String, byte[]> scripts) throws Exception {
        StringBuilder manifest = new StringBuilder();
        for (Map.Entry<String, byte[]> entry : scripts.entrySet()) {
            for (byte value : MessageDigest.getInstance("SHA-256").digest(entry.getValue())) {
                manifest.append(String.format("%02x", value & 0xff));
            }
            manifest.append("  ").append(entry.getKey()).append('\n');
        }
        return manifest.toString();
    }

    private Path jar(Map<String, byte[]> scripts, String manifest) throws IOException {
        Manifest metadata = new Manifest();
        metadata.getMainAttributes().putValue("Manifest-Version", "1.0");
        Path file = Files.createTempFile(directory, "candidate-", ".jar");
        try (JarOutputStream archive = new JarOutputStream(Files.newOutputStream(file), metadata)) {
            add(archive, "BOOT-INF/classes/com/windsoft/shipyard/ShipyardApplication.class", new byte[]{1});
            String root = "BOOT-INF/classes/db/";
            if (manifest != null) add(archive, root + "platform-migrations.sha256", manifest.getBytes(StandardCharsets.UTF_8));
            for (Map.Entry<String, byte[]> script : scripts.entrySet()) {
                add(archive, root + script.getKey(), script.getValue());
            }
        }
        return file;
    }

    private void add(JarOutputStream archive, String path, byte[] bytes) throws IOException {
        archive.putNextEntry(new JarEntry(path));
        archive.write(bytes);
        archive.closeEntry();
    }

    private int tableCount(Statement statement, String name) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE name='" + name + "'")) {
            return rows.next() ? rows.getInt(1) : -1;
        }
    }
}
