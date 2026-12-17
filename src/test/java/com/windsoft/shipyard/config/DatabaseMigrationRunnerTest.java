package com.windsoft.shipyard.config;

import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.DeployConfigService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xiesong
 * @date 2026-07-26
 * @description SQLite旧库结构升级与配置数据保留回归测试
 */
class DatabaseMigrationRunnerTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void upgradesLegacySchemaWithoutOverwritingExistingConfiguration() throws Exception {
        Path databasePath = temporaryDirectory.resolve("deploy.db");
        DataSource dataSource = dataSource(databasePath);
        createLegacyDatabase(dataSource);
        try (Connection connection = dataSource.getConnection()) {
            assertEquals("V0003__artifact_build_source_and_runtime.sql", PlatformDatabaseMigrations.bundled().apply(connection));
        }

        UploadedFileMapper uploadedFileMapper = mock(UploadedFileMapper.class);
        when(uploadedFileMapper.findUnmatchedFiles()).thenReturn(Collections.emptyList());
        DatabaseMigrationRunner runner = new DatabaseMigrationRunner(
                dataSource,
                uploadedFileMapper,
                mock(DeployConfigService.class)
        );

        runner.run(null);
        runner.run(null);

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            assertTrue(hasColumn(statement, "deploy_config", "code"));
            assertTrue(hasColumn(statement, "deploy_config", "frontend_preserve_paths"));
            assertTrue(hasColumn(statement, "uploaded_file", "config_id"));
            assertTrue(hasTable(statement, "deployment_task"));
            assertEquals(3, PlatformDatabaseMigrations.currentVersion(connection));

            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT name, file_pattern, command, deploy_path, deploy_type, code, frontend_preserve_paths "
                            + "FROM deploy_config WHERE id = 1"
            )) {
                assertTrue(resultSet.next());
                assertEquals("Production Web", resultSet.getString("name"));
                assertEquals("^production\\.zip$", resultSet.getString("file_pattern"));
                assertEquals("nginx -s reload", resultSet.getString("command"));
                assertEquals("/srv/www/production", resultSet.getString("deploy_path"));
                assertEquals("FRONTEND", resultSet.getString("deploy_type"));
                assertNull(resultSet.getString("code"));
                assertEquals("[\"config.js\"]", resultSet.getString("frontend_preserve_paths"));
            }
        }
    }

    @Test
    void productionProtectionRejectsMissingDatabaseInsteadOfCreatingEmptyFile() {
        Path missingDatabase = temporaryDirectory.resolve("missing").resolve("deploy.db");
        SqliteDataSourceConfig config = new SqliteDataSourceConfig();

        assertThrows(IllegalStateException.class, () -> config.dataSource(
                "jdbc:sqlite:" + missingDatabase.toAbsolutePath(),
                "org.sqlite.JDBC",
                "",
                "",
                true
        ));
        assertTrue(java.nio.file.Files.notExists(missingDatabase));
    }

    private DataSource dataSource(Path databasePath) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setUrl("jdbc:sqlite:" + databasePath.toAbsolutePath());
        return dataSource;
    }

    private void createLegacyDatabase(DataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE deploy_config ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, file_pattern TEXT NOT NULL, "
                    + "command TEXT NOT NULL, deploy_path TEXT NOT NULL, command_executor TEXT NOT NULL, "
                    + "working_directory TEXT, deploy_type TEXT NOT NULL, create_time TIMESTAMP NOT NULL, "
                    + "update_time TIMESTAMP NOT NULL)");
            statement.execute("CREATE TABLE uploaded_file ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, size INTEGER NOT NULL, "
                    + "path TEXT NOT NULL, content_type TEXT, upload_time TIMESTAMP NOT NULL, "
                    + "status TEXT NOT NULL, create_time TIMESTAMP NOT NULL, update_time TIMESTAMP NOT NULL)");
            statement.execute("INSERT INTO deploy_config ("
                    + "name, file_pattern, command, deploy_path, command_executor, working_directory, "
                    + "deploy_type, create_time, update_time) VALUES ("
                    + "'Production Web', '^production\\.zip$', 'nginx -s reload', '/srv/www/production', "
                    + "'AUTO', '/srv/www/production', 'FRONTEND', 1700000000000, 1700000000000)");
        }
    }

    private boolean hasColumn(Statement statement, String tableName, String columnName) throws Exception {
        try (ResultSet resultSet = statement.executeQuery("PRAGMA table_info(" + tableName + ")")) {
            while (resultSet.next()) {
                if (columnName.equalsIgnoreCase(resultSet.getString("name"))) {
                    return true;
                }
            }
            return false;
        }
    }

    private boolean hasTable(Statement statement, String tableName) throws Exception {
        try (ResultSet resultSet = statement.executeQuery(
                "SELECT COUNT(1) FROM sqlite_master WHERE type = 'table' AND name = '" + tableName + "'"
        )) {
            return resultSet.next() && resultSet.getInt(1) == 1;
        }
    }
}
