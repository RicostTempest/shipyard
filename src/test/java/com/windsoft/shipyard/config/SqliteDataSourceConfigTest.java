package com.windsoft.shipyard.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证缺失 SQLite 数据库的标准初始化、重启数据保留及严格模式
 */
class SqliteDataSourceConfigTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void missingDatabaseCreatesParentsAndStandardTablesByDefault() {
        Path database = temporaryDirectory.resolve("nested/db/deploy.db");
        context(database).run(application -> {
            assertThat(application).hasNotFailed();
            assertThat(database).isRegularFile();
            JdbcTemplate jdbc = new JdbcTemplate(application.getBean(DataSource.class));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sqlite_master WHERE type='table' "
                    + "AND name NOT LIKE 'sqlite_%'", Integer.class)).isEqualTo(20);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM console_account", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("PRAGMA integrity_check", String.class)).isEqualTo("ok");
            assertThat(jdbc.queryForObject("PRAGMA user_version", Integer.class)).isEqualTo(3);
        });
    }

    @Test
    void restartingReusesDatabaseAndPreservesExistingData() {
        Path database = temporaryDirectory.resolve("deploy.db");
        context(database).run(application -> {
            assertThat(application).hasNotFailed();
            JdbcTemplate jdbc = new JdbcTemplate(application.getBean(DataSource.class));
            jdbc.update("INSERT INTO console_account(id, username, is_enabled, is_password_change_required, "
                    + "revision, password_salt, password_hash, create_time, update_time) "
                    + "VALUES (1, 'existing-admin', 1, 0, 7, 'original-salt', 'original-hash', 1, 2)");
        });
        context(database).run(application -> {
            assertThat(application).hasNotFailed();
            JdbcTemplate jdbc = new JdbcTemplate(application.getBean(DataSource.class));
            assertThat(jdbc.queryForObject("SELECT password_hash FROM console_account WHERE id=1", String.class))
                    .isEqualTo("original-hash");
            assertThat(jdbc.queryForObject("SELECT revision FROM console_account WHERE id=1", Integer.class))
                    .isEqualTo(7);
        });
    }

    @Test
    void strictModeRejectsMissingDatabaseWithoutCreatingDirectories() {
        Path database = temporaryDirectory.resolve("missing/db/deploy.db");
        context(database).withPropertyValues("app.database.require-existing=true").run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("SQLite database does not exist");
            assertThat(database.getParent()).doesNotExist();
        });
    }

    @Test
    void strictModeAcceptsExistingStandardDatabase() {
        Path database = temporaryDirectory.resolve("deploy.db");
        context(database).run(application -> assertThat(application).hasNotFailed());
        context(database).withPropertyValues("app.database.require-existing=true")
                .run(application -> assertThat(application).hasNotFailed());
    }

    @Test
    void directoryCannotBeUsedAsDatabaseFile() throws Exception {
        Path database = Files.createDirectory(temporaryDirectory.resolve("deploy.db"));
        context(database).run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("not a regular file");
        });
    }

    @Test
    void newerDatabaseVersionFailsStartupWithoutDowngrading() throws Exception {
        Path database = temporaryDirectory.resolve("deploy.db");
        context(database).run(application -> {
            assertThat(application).hasNotFailed();
            new JdbcTemplate(application.getBean(DataSource.class)).execute("PRAGMA user_version = 99");
        });
        context(database).run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasStackTraceContaining("SQLite 版本 99");
        });
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + database)) {
            assertThat(PlatformDatabaseMigrations.currentVersion(connection)).isEqualTo(99);
        }
    }

    private ApplicationContextRunner context(Path database) {
        return new ApplicationContextRunner()
                .withUserConfiguration(SqliteDataSourceConfig.class)
                .withPropertyValues("spring.datasource.url=jdbc:sqlite:" + database,
                        "spring.datasource.driver-class-name=org.sqlite.JDBC");
    }
}
