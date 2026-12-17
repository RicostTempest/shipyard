package com.windsoft.shipyard.config;

import com.windsoft.shipyard.ShipyardApplication;
import com.windsoft.shipyard.dto.ConsoleUserRequest;
import com.windsoft.shipyard.dto.DeployConfigRequest;
import com.windsoft.shipyard.dto.DeploymentProjectRequest;
import com.windsoft.shipyard.dto.DeploymentProjectVO;
import com.windsoft.shipyard.service.ConsoleAuthService;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.DeploymentProjectService;
import com.windsoft.shipyard.service.ProjectSqlRepositoryService;
import com.windsoft.shipyard.entity.ProjectSqlScript;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证默认配置自动建库、登录初始化和真实应用重启保留账号
 */
class SqliteBootstrapIntegrationTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void freshInstallAuthenticatesAndRestartPreservesChangedPassword() throws Exception {
        Path database = temporaryDirectory.resolve("nested/db/deploy.db");
        assertThat(database).doesNotExist();
        try (ConfigurableApplicationContext application = start(database)) {
            assertThat(application.getEnvironment().getProperty("app.database.require-existing", Boolean.class))
                    .isFalse();
            assertThat(database).isRegularFile();
            JdbcTemplate jdbc = new JdbcTemplate(application.getBean(DataSource.class));
            assertThat(jdbc.queryForList("SELECT name FROM sqlite_master WHERE type='table'", String.class))
                    .contains("deployment_project", "deployment_project_member", "deploy_config", "console_account");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM console_account", Integer.class)).isEqualTo(1);
            verifyProjectCreation(application);
            ConsoleAuthService auth = application.getBean(ConsoleAuthService.class);
            assertThat(auth.login(new MockHttpServletRequest(), new MockHttpServletResponse(), credentials("admin"))
                    .isAuthenticated()).isTrue();
            ConsoleUserRequest change = credentials("BootstrapPassword2026!");
            change.setCurrentPassword("admin");
            auth.changePassword("admin", change);
            createLegacySqlRepository(application, jdbc);
        }
        try (ConfigurableApplicationContext application = start(database)) {
            ConsoleAuthService auth = application.getBean(ConsoleAuthService.class);
            assertThat(auth.login(new MockHttpServletRequest(), new MockHttpServletResponse(),
                    credentials("BootstrapPassword2026!")).isAuthenticated()).isTrue();
            JdbcTemplate jdbc = new JdbcTemplate(application.getBean(DataSource.class));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM console_account", Integer.class)).isEqualTo(1);
            DeploymentProjectService projects = application.getBean(DeploymentProjectService.class);
            DeployConfigService configs = application.getBean(DeployConfigService.class);
            Long existingService = configs.getConfigByCode("existing-service").get().getId();
            Long newService = configs.getConfigByCode("new-service").get().getId();
            assertThat(projects.list()).containsExactly(new DeploymentProjectVO("test-project", "测试项目",
                    Arrays.asList(existingService, newService)));
            configs.deleteConfig(newService);
            assertThat(projects.list().get(0).getServiceIds()).containsExactly(existingService);
            assertThat(jdbc.queryForList("SELECT name FROM sqlite_master WHERE type='table'", String.class))
                    .contains("service_sql_script", "service_sql_execution", "service_sql_schema_binding")
                    .doesNotContain("project_sql_script", "project_sql_execution");
            assertThat(jdbc.queryForList("SELECT state FROM service_sql_execution ORDER BY id", String.class))
                    .containsExactly("SUCCESS", "INTERRUPTED");
            ProjectSqlRepositoryService repository = application.getBean(ProjectSqlRepositoryService.class);
            ProjectSqlScript script = repository.all(existingService).get(0);
            assertThat(jdbc.queryForObject("SELECT script_id FROM service_sql_execution WHERE id=101", Long.class))
                    .isEqualTo(script.getId());
            assertThat(repository.path(existingService, script.getId())).hasContent("SELECT 1;");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_sql_schema_binding", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("PRAGMA integrity_check", String.class)).isEqualTo("ok");
        }
    }

    private void createLegacySqlRepository(ConfigurableApplicationContext application, JdbcTemplate jdbc) throws Exception {
        Long configId = application.getBean(DeployConfigService.class).getConfigByCode("existing-service").get().getId();
        ProjectSqlScript script = application.getBean(ProjectSqlRepositoryService.class).upload(configId,
                new MockMultipartFile("file", "001-init.sql", "application/sql", "SELECT 1;".getBytes(StandardCharsets.UTF_8)));
        for (int id : Arrays.asList(101, 102)) {
            jdbc.update("INSERT INTO service_sql_execution "
                    + "(id, config_id, script_id, batch_id, target_key, connection_id, script_hash, state) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    id, configId, script.getId(), "batch-" + id, "target", "connection", script.getSha256(),
                    id == 101 ? "SUCCESS" : "RUNNING");
        }
        jdbc.execute("ALTER TABLE service_sql_execution RENAME TO project_sql_execution");
        jdbc.execute("ALTER TABLE service_sql_script RENAME TO project_sql_script");
        jdbc.execute("DROP INDEX uk_service_sql_file");
        jdbc.execute("DROP INDEX idx_service_sql_target");
        jdbc.execute("DROP INDEX idx_service_sql_batch");
        jdbc.execute("ALTER TABLE uploaded_file DROP COLUMN git_branch");
        jdbc.execute("ALTER TABLE uploaded_file DROP COLUMN git_commit");
        jdbc.execute("ALTER TABLE uploaded_file DROP COLUMN build_source");
        jdbc.execute("ALTER TABLE deploy_config DROP COLUMN current_artifact_file_id");
        jdbc.execute("PRAGMA user_version = 0");
    }

    private void verifyProjectCreation(ConfigurableApplicationContext application) {
        DeploymentProjectService projects = application.getBean(DeploymentProjectService.class);
        DeployConfigService configs = application.getBean(DeployConfigService.class);
        DeploymentProjectRequest request = new DeploymentProjectRequest();
        request.setCode("test-project");
        request.setName("测试项目");
        Long existing = configs.saveConfig(com.windsoft.shipyard.dto.ApiModelMapper.toConfig(service("existing-service"))).getId();
        request.setServiceIds(Collections.singletonList(existing));
        request.setNewServices(Arrays.asList(service("new-service"), service("existing-service")));
        assertThatThrownBy(() -> projects.create(request)).isInstanceOf(IllegalArgumentException.class);
        assertThat(projects.list()).isEmpty();
        assertThat(configs.getConfigByCode("new-service")).isEmpty();

        request.setNewServices(Collections.singletonList(service("new-service")));
        assertThat(projects.create(request).getServiceIds()).hasSize(2).contains(existing);
        request.setCode("another-project");
        request.setNewServices(Collections.emptyList());
        assertThatThrownBy(() -> projects.create(request)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(projects.list()).hasSize(1);
    }

    private DeployConfigRequest service(String code) {
        DeployConfigRequest request = new DeployConfigRequest();
        request.setCode(code);
        request.setName(code);
        request.setFilePattern(code + "\\.tar");
        request.setDeployPath(temporaryDirectory.resolve(code).toString());
        request.setCommand("echo publish");
        return request;
    }

    private ConfigurableApplicationContext start(Path database) {
        return new SpringApplicationBuilder(ShipyardApplication.class).web(WebApplicationType.SERVLET).run(
                "--server.port=0", "--server.address=127.0.0.1",
                "--spring.datasource.url=jdbc:sqlite:" + database,
                "--app.resource-root=" + temporaryDirectory,
                "--app.upload-dir=" + temporaryDirectory.resolve("uploads"),
                "--app.auth.enabled=true", "--app.auth.default-username=admin", "--app.auth.default-password=admin",
                "--app.auth.store=" + temporaryDirectory.resolve("users.json"),
                "--app.auth.login-store=" + temporaryDirectory.resolve("logins.json"),
                "--app.project-console.store=" + temporaryDirectory.resolve("projects.json"),
                "--app.runtime-management.store=" + temporaryDirectory.resolve("runtime.json"),
                "--app.database-console.store=" + temporaryDirectory.resolve("connections.json"),
                "--logging.level.root=WARN", "--logging.level.com.windsoft.shipyard=WARN");
    }

    private ConsoleUserRequest credentials(String password) {
        ConsoleUserRequest request = new ConsoleUserRequest();
        request.setUsername("admin");
        request.setPassword(password);
        return request;
    }
}
