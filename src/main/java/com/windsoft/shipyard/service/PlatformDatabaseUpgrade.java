package com.windsoft.shipyard.service;

import com.windsoft.shipyard.config.PlatformDatabaseMigrations;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.sqlite.SQLiteConnection;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 平台自升级替换 JAR 前在线备份 SQLite 并隔离试跑候选脚本
 */
@Service
@RequiredArgsConstructor
public class PlatformDatabaseUpgrade {
    private final DataSource dataSource;

    /**
     * 校验候选包的数据库脚本只能从当前计划追加。
     *
     * @param candidate 待升级的平台 JAR
     * @throws IOException 迁移清单或脚本无法读取、校验失败
     * @throws IllegalArgumentException 候选计划降级或改写已发脚本
     */
    public void validatePlan(Path candidate) throws IOException {
        compatiblePlan(candidate);
    }

    /**
     * 在线生成一致性备份，在第二份副本中执行候选脚本，成功后保留未修改的旧库备份。
     *
     * @param candidate 与准备替换的 JAR 字节一致的候选文件
     * @return 保留的备份文件和试跑达到的脚本
     * @throws IOException 候选制品不合法、备份或临时文件操作失败
     * @throws SQLException 数据库备份、迁移或完整性检查失败
     */
    public Verification rehearse(Path candidate) throws IOException, SQLException {
        PlatformUpdateApplicationService.validateJar(candidate);
        PlatformDatabaseMigrations plan = compatiblePlan(candidate);
        Path backup = null;
        Path rehearsal = null;
        boolean verified = false;
        try {
            try (Connection live = dataSource.getConnection()) {
                Path database = databaseFile(live);
                Path directory = Files.createDirectories(database.getParent().resolve(".platform-upgrade-backups"));
                backup = Files.createTempFile(directory, "platform-", ".sqlite");
                int result = live.unwrap(SQLiteConnection.class).getDatabase().backup("main", backup.toString(), null);
                if (result != 0) throw new SQLException("SQLite 在线备份失败，返回码 " + result);
            }
            rehearsal = Files.createTempFile(backup.getParent(), "rehearsal-", ".sqlite");
            Files.copy(backup, rehearsal, StandardCopyOption.REPLACE_EXISTING);
            String lastScript;
            try (Connection isolated = DriverManager.getConnection("jdbc:sqlite:" + rehearsal)) {
                PlatformDatabaseMigrations.verifyIntegrity(isolated);
                lastScript = plan.apply(isolated);
            }
            verified = true;
            return new Verification(backup, lastScript);
        } finally {
            if (rehearsal != null) Files.deleteIfExists(rehearsal);
            if (!verified && backup != null) Files.deleteIfExists(backup);
        }
    }

    private PlatformDatabaseMigrations compatiblePlan(Path candidate) throws IOException {
        PlatformDatabaseMigrations plan = PlatformDatabaseMigrations.fromJar(candidate);
        plan.requireCompatibleWith(PlatformDatabaseMigrations.bundled());
        return plan;
    }

    private Path databaseFile(Connection connection) throws SQLException, IOException {
        try (Statement statement = connection.createStatement();
             ResultSet databases = statement.executeQuery("PRAGMA database_list")) {
            while (databases.next()) {
                if (!"main".equals(databases.getString("name"))) continue;
                String file = databases.getString("file");
                if (file == null || file.isEmpty()) break;
                return Paths.get(file).toRealPath();
            }
        }
        throw new SQLException("平台数据库未使用持久 SQLite 文件，无法准备升级备份");
    }

    @Value
    public static class Verification {
        Path backup;
        String lastScript;
    }
}
