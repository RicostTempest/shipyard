package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.PlatformRestartLauncher;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import com.windsoft.shipyard.service.PlatformUpdateSettingsService;
import com.windsoft.shipyard.service.frontend.FrontendDeploymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 后端部署稳定路径与失败历史持久化回归测试
 */
class DeployHistoryServiceImplTest {

    @TempDir
    Path tempDirectory;

    private UploadedFileMapper uploadedFileMapper;
    private DeployConfigMapper deployConfigMapper;
    private DeployHistoryMapper deployHistoryMapper;
    private FrontendDeploymentService frontendDeploymentService;
    private DeploymentRecordPersistenceService deploymentRecordPersistenceService;
    private PlatformRestartLauncher platformRestartLauncher;
    private DeployHistoryServiceImpl service;

    @BeforeEach
    void setUp() {
        uploadedFileMapper = mock(UploadedFileMapper.class);
        deployConfigMapper = mock(DeployConfigMapper.class);
        deployHistoryMapper = mock(DeployHistoryMapper.class);
        frontendDeploymentService = mock(FrontendDeploymentService.class);
        deploymentRecordPersistenceService = mock(DeploymentRecordPersistenceService.class);
        platformRestartLauncher = mock(PlatformRestartLauncher.class);
        service = new DeployHistoryServiceImpl(
                uploadedFileMapper,
                deployConfigMapper,
                frontendDeploymentService,
                deploymentRecordPersistenceService,
                platformRestartLauncher
        );
        ReflectionTestUtils.setField(service, "baseMapper", deployHistoryMapper);
    }

    @Test
    void backendDeploymentKeepsExistingCopyPath() throws IOException {
        Path source = tempDirectory.resolve("application.jar");
        Files.write(source, "new-backend".getBytes(StandardCharsets.UTF_8));
        Path target = tempDirectory.resolve("backend");
        UploadedFile file = backendFile(source);
        DeployConfig config = backendConfig(target);
        when(uploadedFileMapper.selectById(1L)).thenReturn(file);
        when(deployConfigMapper.selectById(2L)).thenReturn(config);

        DeployHistory result = service.createDeployment(1L, 2L);

        assertEquals("new-backend", new String(
                Files.readAllBytes(target.resolve("application.jar")),
                StandardCharsets.UTF_8
        ));
        assertEquals(DeployHistory.DeployStatus.SUCCESS.name(), result.getStatus());
        verify(deploymentRecordPersistenceService).saveSuccess(any(DeployHistory.class), any(UploadedFile.class));
        verify(frontendDeploymentService, never()).deploy(any(), any(), any(), any(), any(), any(), any());
        verify(platformRestartLauncher, never()).scheduleRestart(any(), any());
    }

    @Test
    void platformUpdateCopiesJarAndSchedulesDetachedRestart() throws IOException {
        Path source = tempDirectory.resolve("uploaded-platform.jar");
        Files.write(source, "new-platform".getBytes(StandardCharsets.UTF_8));
        Path target = tempDirectory.resolve("platform");
        Path script = tempDirectory.resolve("start-platform.sh");
        Files.write(script, "#!/bin/sh".getBytes(StandardCharsets.UTF_8));
        UploadedFile file = backendFile(source);
        file.setName("shipyard-server.jar");
        DeployConfig config = backendConfig(target);
        config.setCode(PlatformUpdateSettingsService.CONFIG_CODE);
        config.setCommand(script.toString());
        when(uploadedFileMapper.selectById(1L)).thenReturn(file);
        when(deployConfigMapper.selectById(2L)).thenReturn(config);

        DeployHistory result = service.createDeployment(1L, 2L);

        Path deployedJar = target.resolve("shipyard-server.jar").toAbsolutePath().normalize();
        assertEquals("new-platform", new String(Files.readAllBytes(deployedJar), StandardCharsets.UTF_8));
        assertEquals(DeployHistory.DeployStatus.SUCCESS.name(), result.getStatus());
        verify(platformRestartLauncher).validateRestart(script, deployedJar);
        verify(platformRestartLauncher).scheduleRestart(script, deployedJar);
    }

    @Test
    void backendFailureHistoryIsInsertedBeforeExceptionEscapes() throws IOException {
        Path source = tempDirectory.resolve("application.jar");
        Files.write(source, "new-backend".getBytes(StandardCharsets.UTF_8));
        Path invalidTarget = tempDirectory.resolve("target-file");
        Files.write(invalidTarget, "not-directory".getBytes(StandardCharsets.UTF_8));
        when(uploadedFileMapper.selectById(1L)).thenReturn(backendFile(source));
        when(deployConfigMapper.selectById(2L)).thenReturn(backendConfig(invalidTarget));

        assertThrows(DeployHistoryServiceImpl.DeploymentExecutionException.class,
                () -> service.createDeployment(1L, 2L));

        verify(deploymentRecordPersistenceService).saveFailure(any(DeployHistory.class));
    }

    @Test
    void pythonContainerParametersAreInsertedBeforeResolvingServerArtifactPath() throws IOException {
        Path target = tempDirectory.resolve("python release");
        Files.createDirectories(target);
        DeployConfig config = backendConfig(target);
        String template = "PYWORK=/ktwork/python UV_CACHE_DIR=/opt/uv/cache /ktwork/python/bin/start-python-container.sh {{DEPLOY_ARGS}}";
        config.setCommand(template);
        String args = "--project omni-knowledge --image pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110 --restart --sync --package \"{deployFilePath}\" --port 18120 --mount \"/ktwork/python/run/omni-knowledge/browsers\\:/resources/browsers:ro\" --env \"PLAYWRIGHT_BROWSERS_PATH=/resources/browsers\" -- python main.py all";
        Path artifact = target.resolve("omni-knowledge.zip");
        String command = ReflectionTestUtils.invokeMethod(service, "resolveDeployCommand", config,
                "omni-knowledge.zip", tempDirectory.resolve("upload.zip"), artifact, target.toString(), args);
        assertEquals(template.replace("{{DEPLOY_ARGS}}", args).replace("{deployFilePath}", artifact.toString()), command);
        assertEquals(template, config.getCommand());
        String next = ReflectionTestUtils.invokeMethod(service, "resolveDeployCommand", config,
                "omni-knowledge.zip", artifact, artifact, target.toString(), "--project other --port 18121");
        assertEquals(template.replace("{{DEPLOY_ARGS}}", "--project other --port 18121"), next);
    }

    @Test
    void absentArgumentsRemovePlaceholderAndPreserveLegacyCommands() {
        DeployConfig config = backendConfig(tempDirectory);
        config.setCommand("sh start.sh {{DEPLOY_ARGS}}");
        String command = ReflectionTestUtils.invokeMethod(service, "resolveDeployCommand", config,
                "app.zip", tempDirectory.resolve("app.zip"), tempDirectory, tempDirectory.toString(), null);
        assertEquals("sh start.sh", command);
        config.setCommand("sh start.sh --fixed");
        command = ReflectionTestUtils.invokeMethod(service, "resolveDeployCommand", config,
                "app.zip", tempDirectory, tempDirectory, tempDirectory.toString(), "");
        assertEquals("sh start.sh --fixed", command);
    }

    @Test
    void successfulScriptOutputIsCapturedWithoutChangingDeploymentResult() throws IOException {
        ProjectRuntimeService runtime = mock(ProjectRuntimeService.class);
        ReflectionTestUtils.setField(service, "projectRuntimeService", runtime);
        Path source = tempDirectory.resolve("application.jar");
        Files.write(source, "artifact".getBytes(StandardCharsets.UTF_8));
        DeployConfig config = backendConfig(tempDirectory.resolve("backend"));
        config.setCommand("echo SHIPYARD_PID=23456");
        when(uploadedFileMapper.selectById(1L)).thenReturn(backendFile(source));
        when(deployConfigMapper.selectById(2L)).thenReturn(config);
        assertEquals(DeployHistory.DeployStatus.SUCCESS.name(), service.createDeployment(1L, 2L).getStatus());
        verify(runtime).capture(org.mockito.ArgumentMatchers.eq(2L), org.mockito.ArgumentMatchers.contains("SHIPYARD_PID=23456"));
    }

    @Test
    void missingScriptInvalidatesRuntimeControlWithoutFailingDeployment() throws IOException {
        ProjectRuntimeService runtime = mock(ProjectRuntimeService.class);
        ReflectionTestUtils.setField(service, "projectRuntimeService", runtime);
        Path source = tempDirectory.resolve("application.jar");
        Files.write(source, "artifact".getBytes(StandardCharsets.UTF_8));
        when(uploadedFileMapper.selectById(1L)).thenReturn(backendFile(source));
        when(deployConfigMapper.selectById(2L)).thenReturn(backendConfig(tempDirectory.resolve("backend")));
        assertEquals(DeployHistory.DeployStatus.SUCCESS.name(), service.createDeployment(1L, 2L).getStatus());
        verify(runtime).capture(2L, null);
    }

    private UploadedFile backendFile(Path source) {
        UploadedFile file = new UploadedFile();
        file.setId(1L);
        file.setName("application.jar");
        file.setPath(source.toString());
        file.setConfigId(2L);
        file.setStatus(UploadedFile.FileStatus.UN_DEPLOYED.getValue());
        return file;
    }

    private DeployConfig backendConfig(Path target) {
        DeployConfig config = new DeployConfig();
        config.setId(2L);
        config.setName("backend");
        config.setDeployType(DeployConfig.DeployType.BACKEND.getCode());
        config.setDeployPath(target.toString());
        config.setFilePattern(".*\\.jar$");
        config.setCommand("");
        config.setCommandExecutor(DeployConfig.CommandExecutor.AUTO.getCode());
        return config;
    }
}
