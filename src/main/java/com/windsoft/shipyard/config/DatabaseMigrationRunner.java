package com.windsoft.shipyard.config;

import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.DeployConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 执行 SQLite 旧库兼容迁移与中断任务收口
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DatabaseMigrationRunner implements ApplicationRunner {

    private static final String CONFIG_TABLE = "deploy_config";
    private static final String CONFIG_CODE_COLUMN = "code";
    private static final String PRESERVE_PATHS_COLUMN = "frontend_preserve_paths";

    private final DataSource dataSource;
    private final UploadedFileMapper uploadedFileMapper;
    private final DeployConfigService deployConfigService;

    /**
     * 执行 SQLite 幂等结构迁移并收口重启中断任务。
     *
     * @param args Spring Boot 启动参数
     */
    @Override
    public void run(ApplicationArguments args) {
        ensureUploadedFileConfigColumn();
        ensureDeployConfigCodeColumn();
        ensureFrontendPreservePathsColumn();
        ensureDeploymentTaskTable();
        markInterruptedDeploymentTasks();
        backfillUploadedFileConfigRelation();
    }

    private void ensureDeployConfigCodeColumn() {
        if (!hasColumn(CONFIG_TABLE, CONFIG_CODE_COLUMN)) {
            executeMigration(
                    "ALTER TABLE deploy_config ADD COLUMN code TEXT",
                    "Failed to add deploy config code column"
            );
        }
        executeMigration(
                "CREATE UNIQUE INDEX IF NOT EXISTS uk_deploy_config_code ON deploy_config(code) "
                        + "WHERE code IS NOT NULL AND code <> ''",
                "Failed to create deploy config code index"
        );
    }

    private void ensureFrontendPreservePathsColumn() {
        if (hasColumn(CONFIG_TABLE, PRESERVE_PATHS_COLUMN)) {
            return;
        }

        executeMigration(
                "ALTER TABLE deploy_config ADD COLUMN frontend_preserve_paths TEXT NOT NULL DEFAULT '[\"config.js\"]'",
                "Failed to add frontend preserve paths column"
        );
    }

    private void ensureDeploymentTaskTable() {
        executeMigration(
                "CREATE TABLE IF NOT EXISTS deployment_task ("
                        + "task_id TEXT PRIMARY KEY, file_id INTEGER NOT NULL, config_id INTEGER NOT NULL, "
                        + "file_name TEXT NOT NULL, state TEXT NOT NULL, progress INTEGER NOT NULL DEFAULT 0, "
                        + "message TEXT, error TEXT, deployment_id INTEGER, create_time TIMESTAMP NOT NULL, "
                        + "update_time TIMESTAMP NOT NULL, finish_time TIMESTAMP)",
                "Failed to create deployment task table"
        );
        executeMigration(
                "CREATE INDEX IF NOT EXISTS idx_deployment_task_update_time ON deployment_task(update_time)",
                "Failed to create deployment task index"
        );
    }

    private void markInterruptedDeploymentTasks() {
        executeMigration(
                "UPDATE deployment_task SET state = 'INTERRUPTED', progress = 100, "
                        + "message = '平台重启导致任务中断，未确认发布完成', "
                        + "error = '平台重启导致任务中断，未确认发布完成', "
                        + "finish_time = strftime('%s','now') * 1000, update_time = strftime('%s','now') * 1000 "
                        + "WHERE state IN ('PENDING', 'RUNNING')",
                "Failed to close interrupted deployment tasks"
        );
    }

    private boolean hasColumn(String tableName, String columnName) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("PRAGMA table_info(" + tableName + ")")) {
            while (resultSet.next()) {
                if (columnName.equalsIgnoreCase(resultSet.getString("name"))) {
                    return true;
                }
            }
            return false;
        } catch (Exception ex) {
            throw new RuntimeException("Failed to inspect database table: " + tableName, ex);
        }
    }

    private void executeMigration(String sql, String errorMessage) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (Exception ex) {
            throw new RuntimeException(errorMessage, ex);
        }
    }

    private void ensureUploadedFileConfigColumn() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("PRAGMA table_info(uploaded_file)")) {
            boolean hasConfigId = false;
            while (resultSet.next()) {
                if ("config_id".equalsIgnoreCase(resultSet.getString("name"))) {
                    hasConfigId = true;
                    break;
                }
            }

            if (!hasConfigId) {
                log.info("Adding config_id column to uploaded_file table");
                statement.execute("ALTER TABLE uploaded_file ADD COLUMN config_id INTEGER");
            }
        } catch (Exception ex) {
            throw new RuntimeException("Failed to migrate uploaded_file table", ex);
        }
    }

    private void backfillUploadedFileConfigRelation() {
        List<UploadedFile> unmatchedFiles = uploadedFileMapper.findUnmatchedFiles();
        if (unmatchedFiles.isEmpty()) {
            return;
        }

        for (UploadedFile uploadedFile : unmatchedFiles) {
            DeployConfig matchedConfig = deployConfigService.findMatchingConfig(uploadedFile.getName());
            if (matchedConfig == null) {
                continue;
            }

            uploadedFile.setConfigId(matchedConfig.getId());
            uploadedFileMapper.updateById(uploadedFile);
        }
    }
}
