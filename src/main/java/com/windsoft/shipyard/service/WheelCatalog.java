package com.windsoft.shipyard.service;

import com.windsoft.shipyard.service.PythonDependencyRepository.PackageInfo;
import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** 仓库私有的 SQLite 目录。调用方持有仓库锁，连接随操作关闭，不占用迁移中的目录。 */
final class WheelCatalog {
    private static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS wheel_package (name TEXT PRIMARY KEY NOT NULL, display_name TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS wheel_release (name TEXT NOT NULL REFERENCES wheel_package(name), version TEXT NOT NULL, PRIMARY KEY(name,version))",
        "CREATE TABLE IF NOT EXISTS wheel_file (sha256 TEXT PRIMARY KEY NOT NULL CHECK(length(sha256)=64), name TEXT NOT NULL, version TEXT NOT NULL, filename TEXT NOT NULL, kind TEXT NOT NULL, tags TEXT, python_tag TEXT, abi_tag TEXT, platform_tag TEXT, requires_python TEXT, size INTEGER NOT NULL CHECK(size>0), origin TEXT NOT NULL, uploaded_at TEXT, variant INTEGER NOT NULL CHECK(variant IN (0,1)), FOREIGN KEY(name,version) REFERENCES wheel_release(name,version))",
        "CREATE INDEX IF NOT EXISTS idx_wheel_release_files ON wheel_file(name,version,platform_tag)",
        "CREATE TABLE IF NOT EXISTS wheel_source (sha256 TEXT NOT NULL REFERENCES wheel_file(sha256) ON DELETE CASCADE, source_sha TEXT NOT NULL CHECK(length(source_sha)=64), PRIMARY KEY(sha256,source_sha))",
        "CREATE INDEX IF NOT EXISTS idx_wheel_source_hash ON wheel_source(source_sha)",
    };
    private final Path db;
    private final Path pending;

    WheelCatalog(Path root) {
        db = root.resolve("wheelhouse.sqlite");
        pending = root.resolve(".wheelhouse-pending");
    }

    boolean ready() throws IOException {
        PythonDependencyRepository.noLinks(db);
        return Files.isRegularFile(db) && Files.size(db) > 0 && Files.notExists(pending, LinkOption.NOFOLLOW_LINKS);
    }

    // A crash between the compatibility index write and SQLite commit requires a replay.
    void markPending() throws IOException {
        PythonDependencyRepository.noLinks(pending);
        if (Files.notExists(pending, LinkOption.NOFOLLOW_LINKS)) Files.createFile(pending);
        if (!Files.isRegularFile(pending, LinkOption.NOFOLLOW_LINKS) || Files.size(pending) != 0)
            throw new IOException("仓库同步标记异常");
    }

    private Connection open() throws SQLException {
        PythonDependencyRepository.noLinks(db);
        for (String suffix : Arrays.asList("-journal", "-wal", "-shm"))
            PythonDependencyRepository.noLinks(db.resolveSibling(db.getFileName() + suffix));
        Properties options = new Properties();
        options.setProperty("foreign_keys", "true");
        options.setProperty("trusted_schema", "false");
        return DriverManager.getConnection("jdbc:sqlite:" + db.toUri().toASCIIString(), options);
    }

    private static void execute(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) ps.setObject(i + 1, values[i]);
            ps.executeUpdate();
        }
    }

    private static void insert(Connection c, PackageInfo f) throws SQLException {
        String name = PythonPackageArchive.normalize(f.getName());
        execute(c, "INSERT OR IGNORE INTO wheel_package VALUES(?,?)", name, f.getName());
        execute(c, "INSERT OR IGNORE INTO wheel_release VALUES(?,?)", name, f.getVersion());
        String[] tags = Objects.toString(f.getTags(), "").split(" / ");
        execute(c, "INSERT INTO wheel_file VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                f.getId(), name, f.getVersion(), f.getFileName(), f.getType(), f.getTags(),
                tags.length == 3 ? tags[0] : null, tags.length == 3 ? tags[1] : null,
                tags.length == 3 ? tags[2] : null, f.getRequiresPython(), f.getSize(), f.getOrigin(),
                f.getUploadedAt(), f.isVariant() ? 1 : 0);
        if (f.getSourceHashes() != null) for (String hash : f.getSourceHashes())
            execute(c, "INSERT OR IGNORE INTO wheel_source VALUES(?,?)", f.getId(), hash);
    }

    void write(Collection<PackageInfo> entries, String changedId) throws IOException {
        markPending();
        try (Connection c = open()) {
            c.setAutoCommit(false);
            try {
                if (changedId == null) {
                    for (String sql : SCHEMA) execute(c, sql);
                    execute(c, "DELETE FROM wheel_file");
                } else execute(c, "DELETE FROM wheel_file WHERE sha256=?", changedId);
                for (PackageInfo item : entries) insert(c, item);
                execute(c, "DELETE FROM wheel_release WHERE NOT EXISTS (SELECT 1 FROM wheel_file f WHERE f.name=wheel_release.name AND f.version=wheel_release.version)");
                execute(c, "DELETE FROM wheel_package WHERE NOT EXISTS (SELECT 1 FROM wheel_release r WHERE r.name=wheel_package.name)");
                c.commit();
            } catch (SQLException | RuntimeException error) {
                c.rollback();
                throw error;
            }
        } catch (SQLException error) { throw new IOException("写入 Wheel 数据库失败", error); }
        Files.delete(pending);
    }

    List<PackageInfo> query(String id) throws IOException {
        return query(id, null);
    }

    List<PackageInfo> query(String id, String name) throws IOException {
        String sql = "SELECT f.*,p.display_name,s.source_sha FROM wheel_file f JOIN wheel_package p ON f.name=p.name "
                + "LEFT JOIN wheel_source s ON s.sha256=f.sha256 "
                + (id != null ? "WHERE f.sha256=? " : name != null ? "WHERE f.name=? " : "") + "ORDER BY f.name,f.version,f.filename,f.sha256,s.source_sha";
        Map<String, PackageInfo> result = new LinkedHashMap<>();
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            if (id != null || name != null) ps.setString(1, id == null ? name : id);
            try (ResultSet rows = ps.executeQuery()) {
                while (rows.next()) {
                    String hash = rows.getString("sha256");
                    PackageInfo item = result.get(hash);
                    if (item == null) {
                        item = new PackageInfo();
                        item.setId(hash);
                        item.setSha256(hash);
                        item.setName(rows.getString("display_name"));
                        item.setVersion(rows.getString("version"));
                        item.setFileName(rows.getString("filename"));
                        item.setType(rows.getString("kind"));
                        item.setTags(rows.getString("tags"));
                        item.setRequiresPython(rows.getString("requires_python"));
                        item.setSize(rows.getLong("size"));
                        item.setOrigin(rows.getString("origin"));
                        item.setUploadedAt(rows.getString("uploaded_at"));
                        item.setVariant(rows.getBoolean("variant"));
                        ProjectResourceStorage.validateName(item.getFileName());
                        if (!hash.matches("[a-f0-9]{64}")) throw new IOException("数据库中存在无效摘要");
                        result.put(hash, item);
                    }
                    String source = rows.getString("source_sha");
                    if (source != null) item.getSourceHashes().add(source);
                }
            }
        } catch (SQLException error) { throw new IOException("查询 Wheel 数据库失败", error); }
        return new ArrayList<>(result.values());
    }
}
