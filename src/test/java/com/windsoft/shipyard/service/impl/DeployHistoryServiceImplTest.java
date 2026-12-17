package com.windsoft.shipyard.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.ProjectProfile;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.PlatformRestartLauncher;
import com.windsoft.shipyard.service.PlatformDatabaseUpgrade;
import com.windsoft.shipyard.service.ProjectConsoleService;
import com.windsoft.shipyard.service.ProjectResourceStorage;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import com.windsoft.shipyard.service.PythonDependencyRepository;
import com.windsoft.shipyard.service.ReleaseArtifact;
import com.windsoft.shipyard.service.RuntimeCommandRunner;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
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
    private PlatformDatabaseUpgrade platformDatabaseUpgrade;
    private DeployHistoryServiceImpl service;

    @BeforeEach
    void setUp() {
        uploadedFileMapper = mock(UploadedFileMapper.class);
        deployConfigMapper = mock(DeployConfigMapper.class);
        deployHistoryMapper = mock(DeployHistoryMapper.class);
        frontendDeploymentService = mock(FrontendDeploymentService.class);
        deploymentRecordPersistenceService = mock(DeploymentRecordPersistenceService.class);
        platformRestartLauncher = mock(PlatformRestartLauncher.class);
        platformDatabaseUpgrade = mock(PlatformDatabaseUpgrade.class);
        service = new DeployHistoryServiceImpl(
                uploadedFileMapper,
                deployConfigMapper,
                frontendDeploymentService,
                deploymentRecordPersistenceService,
                platformRestartLauncher, mock(com.windsoft.shipyard.service.DeploymentAdmissionService.class),
                platformDatabaseUpgrade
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
    void missingPythonWheelsStopBeforeReplacingThePublishedArtifact() throws IOException {
        assertBlockedPythonDependency(null, "", "false", "");
    }

    @Test
    void directCodeUpdateHonorsRepositoryOnlinePolicy() throws IOException {
        assertBlockedPythonDependency(null, "", "true",
                "WHEEL_MISSING: offline-only==1.0\nWHEEL_COLLECTION: resolving missing packages online\n");
    }

    @Test
    void registeredReleaseWithoutBundledWheelsStillUsesItsDependencyPolicy() throws IOException {
        assertBlockedPythonDependency(ReleaseArtifact.contentType("1.0", null), "", "true",
                "WHEEL_MISSING: offline-only==1.0\nWHEEL_COLLECTION: resolving missing packages online\n");
    }

    @Test
    void missingPortableWheelStopsBeforeReplacingThePublishedArtifact() throws IOException {
        assertBlockedPythonDependency(ReleaseArtifact.contentType("1.0", "FULL"), "FULL", "true", "");
    }

    @Test
    void portableReleaseRegistersValidatedWheelInSharedRepository() throws IOException {
        Path source = Files.write(tempDirectory.resolve("upload.tar"), new byte[]{1});
        Path directory = Files.createDirectory(tempDirectory.resolve("published"));
        UploadedFile file = backendFile(source);
        file.setContentType(ReleaseArtifact.contentType("1.0", "FULL"));
        DeployConfig config = backendConfig(directory);
        config.setCommand("echo published");
        ProjectProfile profile = new ProjectProfile();
        profile.setRuntime("PYTHON");
        profile.setScript("shipyard-python-start.sh");
        ProjectConsoleService console = mock(ProjectConsoleService.class);
        RuntimeCommandRunner runner = mock(RuntimeCommandRunner.class);
        PythonDependencyRepository repository = new PythonDependencyRepository(
                tempDirectory.resolve("dependency-settings.json").toString(), new ObjectMapper());
        ReflectionTestUtils.setField(service, "projectConsoleService", console);
        ReflectionTestUtils.setField(service, "runtimeCommandRunner", runner);
        ReflectionTestUtils.setField(service, "dependencyRepository", repository);
        ReflectionTestUtils.setField(service, "projectResourceStorage", new ProjectResourceStorage(tempDirectory.toString()));
        when(uploadedFileMapper.selectById(1L)).thenReturn(file);
        when(deployConfigMapper.selectById(2L)).thenReturn(config);
        when(console.profile(2L)).thenReturn(profile);
        when(console.command(2L)).thenReturn("");
        when(console.environment(eq(2L), any(Path.class), eq("FULL")))
                .thenReturn(java.util.Collections.singletonMap("SHIPYARD_DEPENDENCY_MODE", "FULL"));
        String wheelName = "demo_pkg-1.0-py3-none-any.whl";
        when(runner.run(anyList(), isNull(), eq(900), anyMap())).thenAnswer(invocation -> {
            Map<String, String> environment = invocation.getArgument(3);
            Path stage = java.nio.file.Paths.get(environment.get("SHIPYARD_DEPENDENCY_REPOSITORY_STAGE"));
            Path wheels = Files.createDirectory(stage.resolve("repository-wheels"));
            try (ZipOutputStream wheel = new ZipOutputStream(Files.newOutputStream(wheels.resolve(wheelName)))) {
                wheel.putNextEntry(new ZipEntry("demo_pkg-1.0.dist-info/METADATA"));
                wheel.write("Metadata-Version: 2.1\nName: demo-pkg\nVersion: 1.0\n\n".getBytes(StandardCharsets.UTF_8));
            }
            return new RuntimeCommandRunner.Result(0, "DEPENDENCY_PREFLIGHT_PASS\n");
        });

        assertEquals(0, repository.overview().get("packageCount"));
        assertEquals(DeployHistory.DeployStatus.SUCCESS.name(), service.createDeployment(1L, 2L).getStatus());
        assertEquals(1, repository.overview().get("packageCount"));
        assertEquals(wheelName, repository.packages().get(0).getFileName());
    }

    private void assertBlockedPythonDependency(String contentType, String mode, String online, String initialCheck) throws IOException {
        Path source = Files.write(tempDirectory.resolve("upload.tar"), new byte[]{1});
        Path directory = Files.createDirectory(tempDirectory.resolve("published"));
        Path deployed = Files.write(directory.resolve("application.jar"), new byte[]{2});
        UploadedFile file = backendFile(source);
        file.setContentType(contentType);
        DeployConfig config = backendConfig(directory);
        ProjectProfile profile = new ProjectProfile();
        profile.setRuntime("PYTHON");
        profile.setScript("shipyard-python-start.sh");
        ProjectConsoleService console = mock(ProjectConsoleService.class);
        RuntimeCommandRunner runner = mock(RuntimeCommandRunner.class);
        PythonDependencyRepository repository = mock(PythonDependencyRepository.class);
        ReflectionTestUtils.setField(service, "projectConsoleService", console);
        ReflectionTestUtils.setField(service, "runtimeCommandRunner", runner);
        ReflectionTestUtils.setField(service, "dependencyRepository", repository);
        ReflectionTestUtils.setField(service, "projectResourceStorage", new ProjectResourceStorage(tempDirectory.toString()));
        when(uploadedFileMapper.selectById(1L)).thenReturn(file);
        when(deployConfigMapper.selectById(2L)).thenReturn(config);
        when(console.profile(2L)).thenReturn(profile);
        when(console.command(2L)).thenReturn("bash '/unused/shipyard-python-start.sh'");
        Map<String, String> env = new HashMap<>();
        env.put("SHIPYARD_DEPENDENCY_MODE", mode);
        env.put("SHIPYARD_DEPENDENCY_PROJECT_ONLINE", "");
        env.put("PYTHON_ONLINE", online);
        if (mode.isEmpty()) {
            when(console.environment(eq(2L), any(Path.class))).thenReturn(env);
        } else {
            when(console.environment(eq(2L), any(Path.class), eq(mode))).thenReturn(env);
        }
        when(runner.run(anyList(), isNull(), eq(900), anyMap())).thenAnswer(invocation -> {
            Map<String, String> checkEnv = invocation.getArgument(3);
            assertEquals(source.toString(), checkEnv.get("SHIPYARD_ARTIFACT"));
            assertFalse(checkEnv.containsKey("SHIPYARD_DEPENDENCY_OFFLINE"));
            assertEquals(online, checkEnv.get("PYTHON_ONLINE"));
            assertEquals("1", checkEnv.get(mode.isEmpty()
                    ? "SHIPYARD_DEPENDENCY_COLLECT_ONLY" : "SHIPYARD_DEPENDENCY_PREFLIGHT_ONLY"));
            assertEquals(2, Files.readAllBytes(deployed)[0]);
            return new RuntimeCommandRunner.Result(2, initialCheck
                    + "WHEEL_MISSING: missing-demo==2.0\nWHEEL_MISSING: second-demo==3.0\n");
        });
        List<String> logs = new ArrayList<>();
        DeployHistoryServiceImpl.DeploymentExecutionException failure = assertThrows(
                DeployHistoryServiceImpl.DeploymentExecutionException.class,
                () -> service.createDeployment(1L, 2L, null, logs::add));
        assertEquals("Python 发布依赖不足，已停止发布。缺少：missing-demo==2.0、second-demo==3.0", failure.getUserMessage());
        assertTrue(logs.contains("WHEEL_MISSING: missing-demo==2.0"));
        assertEquals(2, Files.readAllBytes(deployed)[0]);
        verify(deploymentRecordPersistenceService).saveFailure(any(DeployHistory.class));
        verify(deploymentRecordPersistenceService, never()).saveSuccess(any(), any());
    }

    @Test
    void currentArtifactLaunchRestoresTheConfirmedPackageWithoutChangingVersionHistory() throws IOException {
        Path source = Files.write(tempDirectory.resolve("retained.jar"), "confirmed".getBytes(StandardCharsets.UTF_8));
        Path target = Files.createDirectory(tempDirectory.resolve("backend"));
        Path deployed = Files.write(target.resolve("application.jar"), "different".getBytes(StandardCharsets.UTF_8));
        DeployConfig config = backendConfig(target);
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        config.setCommand(windows ? "echo MODE=%SHIPYARD_LAUNCH_MODE%" : "echo MODE=$SHIPYARD_LAUNCH_MODE");
        when(uploadedFileMapper.selectById(1L)).thenReturn(backendFile(source));
        when(deployConfigMapper.selectById(2L)).thenReturn(config);
        List<String> output = new ArrayList<>();

        service.launchCurrentArtifact(1L, 2L, null, output::add);

        assertEquals("confirmed", new String(Files.readAllBytes(deployed), StandardCharsets.UTF_8));
        assertTrue(output.contains("MODE=current"));
        verify(deploymentRecordPersistenceService, never()).saveSuccess(any(), any());

        output.clear();
        service.createDeployment(1L, 2L, null, output::add, "");

        assertTrue(output.contains("MODE=publish"));
        verify(deploymentRecordPersistenceService).saveSuccess(any(), any());
    }

    @Test
    void selectedArtifactIsRecordedOnlyAfterRuntimeVerification() throws IOException {
        Path source = Files.write(tempDirectory.resolve("retained.jar"), "selected".getBytes(StandardCharsets.UTF_8));
        Path target = Files.createDirectory(tempDirectory.resolve("backend"));
        DeployConfig config = backendConfig(target);
        config.setCommand("echo ready");
        UploadedFile file = backendFile(source);
        file.setConfigId(2L);
        when(uploadedFileMapper.selectById(1L)).thenReturn(file);
        when(deployConfigMapper.selectById(2L)).thenReturn(config);
        com.windsoft.shipyard.service.ProjectRuntimeService runtime = mock(com.windsoft.shipyard.service.ProjectRuntimeService.class);
        ReflectionTestUtils.setField(service, "projectRuntimeService", runtime);
        org.mockito.Mockito.doThrow(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT, "服务未就绪")).doNothing()
                .when(runtime).verifySelectedArtifactStarted(2L);

        assertThrows(DeployHistoryServiceImpl.DeploymentExecutionException.class,
                () -> service.launchSelectedArtifact(1L, 2L, null, null));
        verify(deploymentRecordPersistenceService, never()).saveRuntimeArtifact(any(), any());

        service.launchSelectedArtifact(1L, 2L, null, null);
        verify(deploymentRecordPersistenceService).saveRuntimeArtifact(2L, 1L);
        verify(deploymentRecordPersistenceService, never()).saveSuccess(any(), any());
    }

    @Test
    void platformUpdateCopiesJarAndSchedulesDetachedRestart() throws Exception {
        Path source = tempDirectory.resolve("uploaded-platform.jar");
        Files.write(source, "new-platform".getBytes(StandardCharsets.UTF_8));
        Path target = tempDirectory.resolve("platform");
        Path script = tempDirectory.resolve("start-platform.sh");
        Files.write(script, "#!/bin/sh".getBytes(StandardCharsets.UTF_8));
        UploadedFile file = backendFile(source);
        file.setName("shipyard-server.jar");
        DeployConfig config = backendConfig(target);
        config.setCode(PlatformUpdateSettingsService.CONFIG_CODE);
        String command = "sh \"" + script + "\" shipyard-server";
        config.setCommand(command);
        config.setCommandExecutor("AUTO");
        when(uploadedFileMapper.selectById(1L)).thenReturn(file);
        when(deployConfigMapper.selectById(2L)).thenReturn(config);
        Files.createDirectories(target);
        Path deployedJar = target.resolve("shipyard-server.jar").toAbsolutePath().normalize();
        Files.write(deployedJar, "old-platform".getBytes(StandardCharsets.UTF_8));
        when(platformDatabaseUpgrade.rehearse(any())).thenAnswer(invocation -> {
            Path staged = invocation.getArgument(0);
            assertEquals("old-platform", new String(Files.readAllBytes(deployedJar), StandardCharsets.UTF_8));
            assertEquals("new-platform", new String(Files.readAllBytes(staged), StandardCharsets.UTF_8));
            return new PlatformDatabaseUpgrade.Verification(tempDirectory.resolve("backup.sqlite"), "V0003__test.sql");
        });

        DeployHistory result = service.createDeployment(1L, 2L);

        assertEquals("new-platform", new String(Files.readAllBytes(deployedJar), StandardCharsets.UTF_8));
        assertEquals("old-platform", new String(Files.readAllBytes(target.resolve("shipyard-server.jar.previous-" + result.getDeployId())),
                StandardCharsets.UTF_8));
        assertEquals(DeployHistory.DeployStatus.SUCCESS.name(), result.getStatus());
        verify(platformRestartLauncher).validateRestart(command, deployedJar);
        verify(platformRestartLauncher).scheduleRestart(command, deployedJar);
    }

    @Test
    void failedDatabaseRehearsalLeavesPreviousJarAndDoesNotRestart() throws Exception {
        Path source = Files.write(tempDirectory.resolve("uploaded.jar"), "bad-upgrade".getBytes(StandardCharsets.UTF_8));
        Path target = Files.createDirectory(tempDirectory.resolve("platform"));
        Path installed = Files.write(target.resolve("shipyard-server.jar"), "old-platform".getBytes(StandardCharsets.UTF_8));
        UploadedFile file = backendFile(source);
        file.setName("shipyard-server.jar");
        DeployConfig config = backendConfig(target);
        config.setCode(PlatformUpdateSettingsService.CONFIG_CODE);
        config.setCommand("sh start-platform.sh");
        when(uploadedFileMapper.selectById(1L)).thenReturn(file);
        when(deployConfigMapper.selectById(2L)).thenReturn(config);
        when(platformDatabaseUpgrade.rehearse(any())).thenThrow(new java.sql.SQLException("migration failed"));

        assertThrows(DeployHistoryServiceImpl.DeploymentExecutionException.class, () -> service.createDeployment(1L, 2L));
        assertEquals("old-platform", new String(Files.readAllBytes(installed), StandardCharsets.UTF_8));
        org.mockito.Mockito.verify(platformRestartLauncher, org.mockito.Mockito.never()).scheduleRestart(any(), any());
        verify(deploymentRecordPersistenceService).saveFailure(any());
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
    void currentArtifactLaunchUsesRestartCaptureForStableRuntimeRecovery() throws IOException {
        ProjectRuntimeService runtime = mock(ProjectRuntimeService.class);
        ReflectionTestUtils.setField(service, "projectRuntimeService", runtime);
        Path source = tempDirectory.resolve("application.jar");
        Files.write(source, "artifact".getBytes(StandardCharsets.UTF_8));
        DeployConfig config = backendConfig(tempDirectory.resolve("backend"));
        config.setCommand("echo restart completed");
        when(uploadedFileMapper.selectById(1L)).thenReturn(backendFile(source));
        when(deployConfigMapper.selectById(2L)).thenReturn(config);

        service.launchCurrentArtifact(1L, 2L, null, line -> { });

        verify(runtime).captureAfterRestart(org.mockito.ArgumentMatchers.eq(2L),
                org.mockito.ArgumentMatchers.contains("restart completed"));
        verify(runtime, never()).capture(any(Long.class), any(String.class));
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
    @Test
    void managedScriptPreservesWorkbenchArgumentsAndResolvesArtifactPath() {
        com.windsoft.shipyard.service.ProjectConsoleService profiles=mock(com.windsoft.shipyard.service.ProjectConsoleService.class);
        ReflectionTestUtils.setField(service,"projectConsoleService",profiles);
        DeployConfig config=backendConfig(tempDirectory);
        when(profiles.command(config.getId())).thenReturn("bash '/srv/python/scripts/shipyard-python-start.sh'");
        Path artifact=tempDirectory.resolve("knowledge.tar");
        String command=ReflectionTestUtils.invokeMethod(service,"resolveDeployCommand",config,"knowledge.tar",artifact,artifact,tempDirectory.toString(),"--restart --sync --package \"{deployFilePath}\" -- python main.py all");
        assertEquals("bash '/srv/python/scripts/shipyard-python-start.sh' --restart --sync --package \""+artifact+"\" -- python main.py all",command);
        command=ReflectionTestUtils.invokeMethod(service,"resolveDeployCommand",config,"knowledge.tar",artifact,artifact,tempDirectory.toString(),null);
        assertEquals("bash '/srv/python/scripts/shipyard-python-start.sh'",command);
    }

    @Test
    void validatedManagedScriptAcceptsParametersWithoutLiteralConfigPlaceholder() {
        DeployConfig config=backendConfig(tempDirectory);config.setCommand("");
        assertThrows(IllegalArgumentException.class,()->com.windsoft.shipyard.service.DeploymentCommandArguments.validate(config,"--restart"));
        com.windsoft.shipyard.service.DeploymentCommandArguments.validate(config,"--restart",true);
        config.setCode(PlatformUpdateSettingsService.CONFIG_CODE);
        assertThrows(IllegalArgumentException.class,()->com.windsoft.shipyard.service.DeploymentCommandArguments.validate(config,"--restart",true));
    }

    @Test
    void runtimePreparationFailureKeepsTheActionableError() throws IOException {
        Path source = tempDirectory.resolve("application.jar"); Files.write(source, "artifact".getBytes(StandardCharsets.UTF_8));
        DeployConfig config = backendConfig(tempDirectory.resolve("backend")); config.setCommand("echo ready");
        when(uploadedFileMapper.selectById(1L)).thenReturn(backendFile(source)); when(deployConfigMapper.selectById(2L)).thenReturn(config);
        com.windsoft.shipyard.service.ProjectConsoleService profiles = mock(com.windsoft.shipyard.service.ProjectConsoleService.class);
        when(profiles.command(2L)).thenReturn("");
        when(profiles.environment(any(), any())).thenThrow(new IllegalStateException("无法同步当前中心版本的内置运行脚本，请检查工作目录权限"));
        ReflectionTestUtils.setField(service, "projectConsoleService", profiles);
        DeployHistoryServiceImpl.DeploymentExecutionException error = assertThrows(DeployHistoryServiceImpl.DeploymentExecutionException.class, () -> service.createDeployment(1L, 2L));
        assertEquals("准备服务运行环境失败：无法同步当前中心版本的内置运行脚本，请检查工作目录权限", error.getUserMessage());
        verify(deploymentRecordPersistenceService).saveFailure(any(DeployHistory.class));
    }
}
