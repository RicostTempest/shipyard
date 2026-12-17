package com.windsoft.shipyard.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 校验 SQLite 持久化路径并创建数据源
 */
@Slf4j
@Configuration
public class SqliteDataSourceConfig {

    private static final String MEMORY_DATABASE = ":memory:";

    private static final String SQLITE_URL_PREFIX = "jdbc:sqlite:";

    /**
     * 创建并迁移 SQLite 数据源，迁移提交后才允许业务 Bean 使用。
     *
     * @param url SQLite JDBC 地址
     * @param driverClassName JDBC 驱动类名
     * @param username 数据库用户名
     * @param password 数据库密码
     * @param requireExisting 是否开启数据库文件必须已经存在的严格模式
     * @return 已完成路径校验的数据源
     * @throws IllegalStateException 数据库路径、脚本清单或迁移执行失败
     */
    @Bean
    public DataSource dataSource(@Value("${spring.datasource.url}") String url,
                                 @Value("${spring.datasource.driver-class-name}") String driverClassName,
                                 @Value("${spring.datasource.username:}") String username,
                                 @Value("${spring.datasource.password:}") String password,
                                 @Value("${app.database.require-existing:false}") boolean requireExisting) {
        Path databasePath = ensureDatabasePath(url, requireExisting);

        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName(driverClassName);
        dataSource.setUrl(url);
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        // 上传与串行部署可能并发写同一个 SQLite；提前获取写事务锁，避免读快照升级时立即 SQLITE_BUSY。
        java.util.Properties properties = new java.util.Properties();
        properties.setProperty("busy_timeout", "15000");
        properties.setProperty("transaction_mode", "IMMEDIATE");
        dataSource.setConnectionProperties(properties);
        try (Connection connection = dataSource.getConnection()) {
            int previous = PlatformDatabaseMigrations.currentVersion(connection);
            String lastApplied = PlatformDatabaseMigrations.bundled().apply(connection);
            log.info("Platform SQLite is ready. Previous version: V{}, last applied: {}", previous, lastApplied);
        } catch (IOException | SQLException failure) {
            throw new IllegalStateException("平台 SQLite 启动迁移失败，尚未开启业务服务。", failure);
        }
        if (databasePath != null) {
            log.info("Using external SQLite database: {}", databasePath);
        }
        return dataSource;
    }

    private Path ensureDatabasePath(String url, boolean requireExisting) {
        if (url == null || !url.startsWith(SQLITE_URL_PREFIX)) {
            return null;
        }

        String rawPath = url.substring(SQLITE_URL_PREFIX.length());
        if (rawPath.trim().isEmpty() || MEMORY_DATABASE.equals(rawPath)) {
            return null;
        }
        Path databasePath = Paths.get(rawPath).toAbsolutePath().normalize();
        Path parent = databasePath.getParent();

        try {
            if (Files.notExists(databasePath) && requireExisting) {
                throw new IllegalStateException(
                        "SQLite database does not exist: " + databasePath
                                + ". Refusing to create an empty production database."
                );
            }
            if (Files.exists(databasePath) && !Files.isRegularFile(databasePath)) {
                throw new IllegalStateException("SQLite database path is not a regular file: " + databasePath);
            }
            if (parent != null && Files.notExists(parent)) {
                Files.createDirectories(parent);
                log.info("Created SQLite database directory: {}", parent);
            }

            if (Files.notExists(databasePath)) {
                Files.createFile(databasePath);
                log.info("Created SQLite database file: {}; standard schema will be initialized before use", databasePath);
            }
            return databasePath;
        } catch (IOException ex) {
            throw new RuntimeException("Failed to prepare SQLite database path: " + databasePath, ex);
        }
    }
}
