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
     * 创建 SQLite 数据源，并在生产保护模式下阻止错误路径生成空数据库。
     *
     * @param url SQLite JDBC 地址
     * @param driverClassName JDBC 驱动类名
     * @param username 数据库用户名
     * @param password 数据库密码
     * @param requireExisting 是否要求数据库文件必须已经存在
     * @return 已完成路径校验的数据源
     * @throws IllegalStateException 生产保护模式下数据库文件不存在时抛出
     */
    @Bean
    public DataSource dataSource(@Value("${spring.datasource.url}") String url,
                                 @Value("${spring.datasource.driver-class-name}") String driverClassName,
                                 @Value("${spring.datasource.username:}") String username,
                                 @Value("${spring.datasource.password:}") String password,
                                 @Value("${app.database.require-existing:true}") boolean requireExisting) {
        Path databasePath = ensureDatabasePath(url, requireExisting);

        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName(driverClassName);
        dataSource.setUrl(url);
        dataSource.setUsername(username);
        dataSource.setPassword(password);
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
            if (parent != null && Files.notExists(parent)) {
                Files.createDirectories(parent);
                log.info("Created SQLite database directory: {}", parent);
            }

            if (Files.notExists(databasePath)) {
                Files.createFile(databasePath);
                log.info("Created SQLite database file: {}", databasePath);
            }
            return databasePath;
        } catch (IOException ex) {
            throw new RuntimeException("Failed to prepare SQLite database path: " + databasePath, ex);
        }
    }
}
