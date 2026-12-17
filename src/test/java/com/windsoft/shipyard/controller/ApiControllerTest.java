package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.AgentReleaseEventService;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.DeploymentTaskService;
import com.windsoft.shipyard.service.PlatformUpdateSettingsService;
import com.windsoft.shipyard.service.UploadedFileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;
import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 显式配置上传与部署任务查询接口测试
 */
class ApiControllerTest {

    private UploadedFileService uploadedFileService;
    private DeploymentTaskService deploymentTaskService;
    private DeployConfigService deployConfigService;
    private AgentReleaseEventService agentReleaseEventService;
    private PlatformUpdateSettingsService platformUpdateSettingsService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        uploadedFileService = mock(UploadedFileService.class);
        deploymentTaskService = mock(DeploymentTaskService.class);
        deployConfigService = mock(DeployConfigService.class);
        agentReleaseEventService = mock(AgentReleaseEventService.class);
        platformUpdateSettingsService = mock(PlatformUpdateSettingsService.class);
        ApiController controller = new ApiController(
                deployConfigService,
                uploadedFileService,
                mock(DeployHistoryService.class),
                deploymentTaskService,
                agentReleaseEventService,
                platformUpdateSettingsService
        );
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void platformUpdateSettingsCanBeReadAndSaved() throws Exception {
        com.windsoft.shipyard.dto.PlatformUpdateSettings settings = new com.windsoft.shipyard.dto.PlatformUpdateSettings(
                "shipyard-server.jar",
                "/home/ktwork/java/sources",
                "/home/ktwork/java/bin/start-jdk17.sh"
        );
        when(platformUpdateSettingsService.getSettings()).thenReturn(settings);
        when(platformUpdateSettingsService.saveSettings(any())).thenReturn(settings);

        mockMvc.perform(get("/api/platform-update/settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.artifactName").value("shipyard-server.jar"));

        mockMvc.perform(put("/api/platform-update/settings")
                        .contentType("application/json")
                        .content("{\"artifactName\":\"shipyard-server.jar\","
                                + "\"uploadDirectory\":\"/home/ktwork/java/sources\","
                                + "\"startupScript\":\"/home/ktwork/java/bin/start-jdk17.sh\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startupCommand").value("/home/ktwork/java/bin/start-jdk17.sh"));

        verify(platformUpdateSettingsService).saveSettings(any());
    }

    @Test
    void uploadPassesExplicitConfigIdToService() throws Exception {
        MockMultipartFile multipartFile = new MockMultipartFile(
                "file",
                "frontend.zip",
                "application/zip",
                "zip".getBytes()
        );
        UploadedFile uploadedFile = new UploadedFile();
        uploadedFile.setId(31L);
        uploadedFile.setName("frontend.zip");
        uploadedFile.setConfigId(12L);
        uploadedFile.setStatus(UploadedFile.FileStatus.UN_DEPLOYED.getValue());
        when(uploadedFileService.saveFile(any(), any())).thenReturn(uploadedFile);

        mockMvc.perform(multipart("/api/files")
                        .file(multipartFile)
                        .param("configId", "12"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(31L))
                .andExpect(jsonPath("$.configId").value(12L));

        verify(uploadedFileService).saveFile(any(), org.mockito.ArgumentMatchers.eq(12L));
    }

    @Test
    void frontendUploadResolvesCodeAndPassesInternalIdToService() throws Exception {
        DeployConfig config = frontendConfig(12L, "admin-web");
        when(deployConfigService.resolveConfigReference("admin-web")).thenReturn(Optional.of(config));
        MockMultipartFile multipartFile = new MockMultipartFile(
                "file",
                "frontend.zip",
                "application/zip",
                "zip".getBytes()
        );
        UploadedFile uploadedFile = new UploadedFile();
        uploadedFile.setId(31L);
        uploadedFile.setName("frontend.zip");
        uploadedFile.setConfigId(12L);
        uploadedFile.setStatus(UploadedFile.FileStatus.UN_DEPLOYED.getValue());
        when(uploadedFileService.saveFile(any(), eq(12L))).thenReturn(uploadedFile);

        mockMvc.perform(multipart("/api/frontend/files")
                        .file(multipartFile)
                        .param("deployConfigCode", "admin-web"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.configId").value(12L));

        verify(uploadedFileService).saveFile(any(), eq(12L));
    }

    @Test
    void frontendAsyncDeploymentResolvesCodeAndPassesInternalIdToService() throws Exception {
        DeployConfig config = frontendConfig(12L, "admin-web");
        when(deployConfigService.resolveConfigReference("admin-web")).thenReturn(Optional.of(config));
        DeploymentTaskStatus task = new DeploymentTaskStatus(
                "task-code",
                31L,
                12L,
                "frontend.zip",
                "PENDING",
                0,
                "等待执行",
                false,
                null,
                null
        );
        when(deploymentTaskService.startDeployment(31L, 12L)).thenReturn(task);

        mockMvc.perform(post("/api/frontend/deploy/async")
                        .param("fileId", "31")
                        .param("deployConfigCode", "admin-web"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.configId").value(12L));

        verify(deploymentTaskService).startDeployment(31L, 12L);
    }

    @Test
    void taskQueryReturnsPersistedStatus() throws Exception {
        DeploymentTaskStatus status = new DeploymentTaskStatus(
                "task-1",
                31L,
                12L,
                "frontend.zip",
                "SUCCESS",
                100,
                "发布完成",
                true,
                9L,
                null
        );
        when(deploymentTaskService.getTask("task-1")).thenReturn(Optional.of(status));

        mockMvc.perform(get("/api/deploy/tasks/task-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("SUCCESS"))
                .andExpect(jsonPath("$.completed").value(true))
                .andExpect(jsonPath("$.deploymentId").value(9L));
    }

    @Test
    void taskQueryReturnsNotFoundForUnknownTask() throws Exception {
        when(deploymentTaskService.getTask("missing")).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/deploy/tasks/missing"))
                .andExpect(status().isNotFound());
    }

    @Test
    void capabilitiesAdvertiseAtomicReleaseAndDigestVerification() throws Exception {
        mockMvc.perform(get("/api/capabilities"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.releaseApiVersion").value(1))
                .andExpect(jsonPath("$.atomicArtifactRelease").value(true))
                .andExpect(jsonPath("$.sha256Verification").value(true))
                .andExpect(jsonPath("$.deploymentArguments").value(true))
                .andExpect(jsonPath("$.deploymentArgumentsPlaceholder").value("{{DEPLOY_ARGS}}"))
                .andExpect(jsonPath("$.agentReleaseEvents").value(true))
                .andExpect(jsonPath("$.platformUpdateMonitor").value(true))
                .andExpect(jsonPath("$.instanceId").isNotEmpty());
    }

    @Test
    void atomicReleaseValidatesDigestAndStartsDeployment() throws Exception {
        DeployConfig config = backendConfig(11L, "api-aggregation", "API聚合");
        when(deployConfigService.resolveConfigReference("api-aggregation")).thenReturn(Optional.of(config));
        MockMultipartFile multipartFile = new MockMultipartFile(
                "file",
                "swagger-translation.jar",
                "application/java-archive",
                "jar-content".getBytes()
        );
        UploadedFile uploadedFile = new UploadedFile();
        uploadedFile.setId(41L);
        uploadedFile.setName("swagger-translation.jar");
        uploadedFile.setConfigId(11L);
        when(uploadedFileService.saveFile(any(), eq(11L))).thenReturn(uploadedFile);
        DeploymentTaskStatus task = new DeploymentTaskStatus(
                "release-task",
                41L,
                11L,
                "swagger-translation.jar",
                "PENDING",
                0,
                "发布任务已创建",
                false,
                null,
                null
        );
        when(deploymentTaskService.startDeployment(41L, 11L, "")).thenReturn(task);

        mockMvc.perform(multipart("/api/releases")
                        .file(multipartFile)
                        .param("deployConfig", "api-aggregation")
                        .param("sha256", "e88d9097d0195e23f044c1164888ff29c22a1adb3732cd8917fcb454539b1641")
                        .param("source", "codex"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.taskId").value("release-task"))
                .andExpect(jsonPath("$.fileId").value(41L));

        verify(uploadedFileService).saveFile(any(), eq(11L));
        verify(deploymentTaskService).startDeployment(41L, 11L, "");
        verify(agentReleaseEventService).publish(task, "codex");
    }

    @Test
    void atomicReleasePassesCompleteShFragmentToOnlyThisTask() throws Exception {
        DeployConfig config = backendConfig(11L, "api-aggregation", "API聚合");
        config.setCommand("sh start-python-container.sh {{DEPLOY_ARGS}}");
        String args = "--project omni-knowledge --port 18120 -- python main.py all";
        when(deployConfigService.resolveConfigReference("api-aggregation")).thenReturn(Optional.of(config));
        MockMultipartFile multipartFile = new MockMultipartFile(
                "file",
                "swagger-translation.jar",
                "application/java-archive",
                "jar-content".getBytes()
        );
        UploadedFile uploadedFile = new UploadedFile();
        uploadedFile.setId(41L);
        uploadedFile.setName("swagger-translation.jar");
        uploadedFile.setConfigId(11L);
        when(uploadedFileService.saveFile(any(), eq(11L))).thenReturn(uploadedFile);
        DeploymentTaskStatus task = new DeploymentTaskStatus(
                "release-task",
                41L,
                11L,
                "swagger-translation.jar",
                "PENDING",
                0,
                "发布任务已创建",
                false,
                null,
                null
        );
        when(deploymentTaskService.startDeployment(41L, 11L, args)).thenReturn(task);

        mockMvc.perform(multipart("/api/releases")
                        .file(multipartFile)
                        .param("deployConfig", "api-aggregation")
                        .param("sha256", "e88d9097d0195e23f044c1164888ff29c22a1adb3732cd8917fcb454539b1641")
                        .param("deploymentArgs", args)
                        .param("source", "codex"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.taskId").value("release-task"))
                .andExpect(jsonPath("$.fileId").value(41L));

        verify(uploadedFileService).saveFile(any(), eq(11L));
        verify(deploymentTaskService).startDeployment(41L, 11L, args);
        verify(agentReleaseEventService).publish(task, "codex");
    }

    @Test
    void atomicReleaseRejectsDigestMismatchBeforeSaving() throws Exception {
        DeployConfig config = backendConfig(11L, "api-aggregation", "API聚合");
        when(deployConfigService.resolveConfigReference("api-aggregation")).thenReturn(Optional.of(config));
        MockMultipartFile multipartFile = new MockMultipartFile(
                "file",
                "swagger-translation.jar",
                "application/java-archive",
                "jar-content".getBytes()
        );

        mockMvc.perform(multipart("/api/releases")
                        .file(multipartFile)
                        .param("deployConfig", "api-aggregation")
                        .param("sha256", String.join("", Collections.nCopies(64, "0"))))
                .andExpect(status().isBadRequest());

        verify(uploadedFileService, org.mockito.Mockito.never()).saveFile(any(), any());
        verify(deploymentTaskService, org.mockito.Mockito.never()).startDeployment(any(), any());
    }

    @Test
    void atomicReleaseDiscardsSavedArtifactWhenTaskCreationFails() throws Exception {
        DeployConfig config = backendConfig(11L, "api-aggregation", "API聚合");
        when(deployConfigService.resolveConfigReference("api-aggregation")).thenReturn(Optional.of(config));
        MockMultipartFile multipartFile = new MockMultipartFile(
                "file",
                "swagger-translation.jar",
                "application/java-archive",
                "jar-content".getBytes()
        );
        UploadedFile uploadedFile = new UploadedFile();
        uploadedFile.setId(41L);
        uploadedFile.setName("swagger-translation.jar");
        uploadedFile.setConfigId(11L);
        when(uploadedFileService.saveFile(any(), eq(11L))).thenReturn(uploadedFile);
        when(deploymentTaskService.startDeployment(41L, 11L, ""))
                .thenThrow(new IllegalStateException("task insert failed"));

        mockMvc.perform(multipart("/api/releases")
                        .file(multipartFile)
                        .param("deployConfig", "api-aggregation")
                        .param("sha256", "e88d9097d0195e23f044c1164888ff29c22a1adb3732cd8917fcb454539b1641"))
                .andExpect(status().isInternalServerError());

        verify(uploadedFileService).deleteFile(41L);
    }

    @Test
    void releaseRejectsArgumentsWithoutPlaceholderBeforeSavingArtifact() throws Exception {
        DeployConfig config = backendConfig(11L, "python-center", "Python中心");
        config.setCommand("sh start.sh");
        when(deployConfigService.resolveConfigReference("python-center")).thenReturn(Optional.of(config));
        mockMvc.perform(multipart("/api/releases")
                        .file(new MockMultipartFile("file", "app.zip", "application/zip", "zip".getBytes()))
                        .param("deployConfig", "python-center")
                        .param("sha256", String.join("", Collections.nCopies(64, "0")))
                        .param("deploymentArgs", "--port 18120"))
                .andExpect(status().isBadRequest());
        verify(uploadedFileService, org.mockito.Mockito.never()).saveFile(any(), any());
        verify(deploymentTaskService, org.mockito.Mockito.never()).startDeployment(any(), any(), any());
    }

    private DeployConfig frontendConfig(Long id, String code) {
        DeployConfig config = new DeployConfig();
        config.setId(id);
        config.setCode(code);
        config.setDeployType(DeployConfig.DeployType.FRONTEND.getCode());
        return config;
    }

    private DeployConfig backendConfig(Long id, String code, String name) {
        DeployConfig config = new DeployConfig();
        config.setId(id);
        config.setCode(code);
        config.setName(name);
        config.setDeployType(DeployConfig.DeployType.BACKEND.getCode());
        return config;
    }
}
