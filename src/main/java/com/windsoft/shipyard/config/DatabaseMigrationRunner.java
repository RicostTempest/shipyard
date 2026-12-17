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
import java.sql.Statement;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 启动后收口中断任务并补齐旧上传记录的服务归属
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DatabaseMigrationRunner implements ApplicationRunner {

    private final DataSource dataSource;
    private final UploadedFileMapper uploadedFileMapper;
    private final DeployConfigService deployConfigService;

    /**
     * 平台数据库迁移提交后，收口重启中断任务并补齐旧上传记录的服务归属。
     *
     * @param args Spring Boot 启动参数
     */
    @Override
    public void run(ApplicationArguments args) {
        markInterruptedDeploymentTasks();
        executeMigration("UPDATE service_sql_execution SET state = 'INTERRUPTED', "
                + "error = '平台重启，执行结果未知，请核查数据库后决定是否重试', "
                + "finished_at = strftime('%s','now') * 1000 WHERE state IN ('PENDING','RUNNING')",
                "Failed to close interrupted service SQL executions");
        backfillUploadedFileConfigRelation();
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

    private void executeMigration(String sql, String errorMessage) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (Exception ex) {
            throw new RuntimeException(errorMessage, ex);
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
