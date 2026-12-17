package com.windsoft.shipyard.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.Parameter;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.service.ConsoleRelationalStore;
import com.windsoft.shipyard.service.DeploymentTaskService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 统一响应、参数校验、数据库分页和兼容 API 的端到端契约测试
 */
@SpringBootTest(properties = {
        "app.auth.enabled=false",
        "app.platform-update.store=target/test-data/ManagementApiTests-platform-defaults.json",
        "app.database.require-existing=false",
        "spring.datasource.url=jdbc:sqlite:target/test-data/management-api-tests.db",
        "app.upload-dir=target/test-data/management-api-uploads"
})
// 本类验证业务响应；真实会话权限由 ConsoleAuthIntegrationTest 单独覆盖。
@AutoConfigureMockMvc(addFilters = false)
@Transactional(rollbackFor = Exception.class)
class ManagementApiTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ConsoleRelationalStore consoleStore;

    @Autowired
    private DeployHistoryMapper historyMapper;

    @Autowired
    private com.windsoft.shipyard.service.DeployConfigService configService;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @MockBean
    private DeploymentTaskService taskService;

    @Autowired
    private com.windsoft.shipyard.service.DeploymentAdmissionService admission;

    @Test
    void platformUploadAndSettingsAreBlockedWhileBusinessDeploymentIsReserved() throws Exception {
        long config = createConfig();
        admission.reserve("settings-busy-test", config);
        try {
            mockMvc.perform(get("/api/v2/platform-update/status"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.updateAllowed").value(false))
                    .andExpect(jsonPath("$.data.activeCount").value(1));
            mockMvc.perform(multipart("/api/v2/platform-update/upload")
                    .file(new MockMultipartFile("file", "shipyard-server.jar", "application/java-archive", new byte[]{1})))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(409));
            String base = java.nio.file.Paths.get("target/test-data").toAbsolutePath().toString().replace("\\", "/");
            mockMvc.perform(put("/api/v2/platform-update/settings").contentType("application/json")
                    .content("{\"artifactName\":\"shipyard-server.jar\",\"uploadDirectory\":\"" + base + "\",\"startupScript\":\"" + base + "/start.cmd\"}"))
                    .andExpect(status().isConflict());
        } finally {
            admission.release("settings-busy-test");
        }
    }

    @Test
    void platformUpdateCommandIsSavedAndReadBackFromDatabase() throws Exception {
        String directory = java.nio.file.Paths.get("target/test-data/platform uploads").toAbsolutePath().toString().replace("\\", "/");
        String command = "sh /home/ktwork/java/bin/shipyard-java-start.sh shipyard-server --profile=prod";
        mockMvc.perform(put("/api/v2/platform-update/settings").contentType("application/json")
                .content("{\"artifactName\":\"shipyard-server.jar\",\"uploadDirectory\":\"" + directory + "\",\"startupCommand\":\"" + command + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.startupCommand").value(command))
                .andExpect(jsonPath("$.data.uploadDirectory").value(directory));
        mockMvc.perform(get("/api/v2/platform-update/settings"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.startupCommand").value(command))
                .andExpect(jsonPath("$.data.uploadDirectory").value(directory))
                .andExpect(jsonPath("$.data.startupScript").doesNotExist());
    }

    @Test
    void defaultsAndStatusAreReadableButWrongPackageCannotStartUpdate() throws Exception {
        mockMvc.perform(get("/api/v2/platform-update/defaults"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.artifactName").isString());
        mockMvc.perform(get("/api/v2/platform-update/status"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.updateAllowed").value(true))
                .andExpect(jsonPath("$.data.configured").isBoolean());
        mockMvc.perform(multipart("/api/v2/platform-update/upload")
                .file(new MockMultipartFile("file", "wrong-package.zip", "application/zip", new byte[]{1})))
                .andExpect(status().isBadRequest());
    }

    @Test
    void consoleAliasesForwardToTheProductionEntry() throws Exception {
        mockMvc.perform(get("/")).andExpect(status().isOk()).andExpect(forwardedUrl("/console/index.html"));
        mockMvc.perform(get("/console")).andExpect(status().isOk()).andExpect(forwardedUrl("/console/index.html"));
        mockMvc.perform(get("/console/")).andExpect(status().isOk()).andExpect(forwardedUrl("/console/index.html"));
    }

    @Test
    void previewsEnvAndSavesServiceWithEditableParameters() throws Exception {
        mockMvc.perform(multipart("/api/v2/configs/parameters/preview-env").file(new MockMultipartFile(
                        "file", ".env", "text/plain", "APP_MODE=qa\nAPP_TOKEN=example-value\n".getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data[0].value").value("qa"))
                .andExpect(jsonPath("$.data[1].secret").value(true));
        mockMvc.perform(post("/api/v2/configs/parameters/preview-env").contentType("application/json")
                        .content(objectMapper.createObjectNode().put("text", "export APP_MODE=预览\nAPP_TOKEN=example-value").toString()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data[0].value").value("预览"))
                .andExpect(jsonPath("$.data[1].secret").value(true));
        mockMvc.perform(post("/api/v2/configs/parameters/preview-env").contentType("application/json")
                        .content("{\"text\":\"INVALID\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(".env 第 1 行缺少等号"));
        ObjectNode draft = (ObjectNode) objectMapper.readTree(configJson("统一配置"));
        draft.put("deployType", "FREE_SCRIPT");
        draft.putObject("profile").putArray("parameters")
                .addObject().put("name", "APP_MODE").put("value", "qa-edited");
        String response = mockMvc.perform(post("/api/v2/configs").contentType("application/json").content(draft.toString()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long id = objectMapper.readTree(response).path("data").path("id").asLong();
        mockMvc.perform(get("/api/v2/configs/{id}/parameters", id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.parameters[0].value").value("qa-edited"));
        draft.put("name", "新的名称");
        draft.putObject("profile").putArray("parameters")
                .addObject().put("name", "APP_MODE").put("value", "updated");
        mockMvc.perform(put("/api/v2/configs/{id}", id).contentType("application/json").content(draft.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("新的名称"));
        mockMvc.perform(get("/api/v2/configs/{id}/parameters", id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.parameters[0].value").value("updated"));
    }

    @Test
    void keepsParametersWhenSwitchingLaunchModes() throws Exception {
        ObjectNode draft = (ObjectNode) objectMapper.readTree(configJson("切换启动模式"));
        ArrayNode parameters = draft.putObject("profile").putArray("parameters");
        parameters.addObject().put("name", "APP_MODE").put("label", "环境").put("defaultValue", "prod").put("value", "qa");
        parameters.addObject().put("name", "APP_TOKEN").put("defaultValue", "default-token").put("value", "saved-token").put("required", true);
        parameters.addObject().put("name", "APP_PASSWORD").put("defaultValue", "default-password").put("value", "saved-password");
        String response = mockMvc.perform(post("/api/v2/configs").contentType("application/json").content(draft.toString()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long id = objectMapper.readTree(response).path("data").path("id").asLong();
        List<Parameter> original = consoleStore.loadProjectSettings().getProjects().get(Long.toString(id)).getParameters();

        draft.remove("profile");
        draft.put("deployType", "DOCKER_COMMAND").put("command", "docker run redis:7-alpine");
        mockMvc.perform(put("/api/v2/configs/{id}", id).contentType("application/json").content(draft.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.deployType").value("DOCKER_COMMAND"));
        assertEquals(original, consoleStore.loadProjectSettings().getProjects().get(Long.toString(id)).getParameters());

        String maskedResponse = mockMvc.perform(get("/api/v2/configs/{id}/parameters", id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.parameters[0].value").value("qa"))
                .andExpect(jsonPath("$.data.parameters[1].defaultValue").value(""))
                .andExpect(jsonPath("$.data.parameters[1].value").isEmpty())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        ObjectNode edited = (ObjectNode) objectMapper.readTree(maskedResponse).path("data");
        ((ObjectNode) edited.path("parameters").get(1)).put("value", "updated-token");
        ((ObjectNode) edited.path("parameters").get(2)).put("defaultValue", "updated-default-password");
        draft.put("deployType", "FREE_SCRIPT").put("command", "echo ready");
        draft.set("profile", edited);
        mockMvc.perform(put("/api/v2/configs/{id}", id).contentType("application/json").content(draft.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.deployType").value("FREE_SCRIPT"));
        List<Parameter> saved = consoleStore.loadProjectSettings().getProjects().get(Long.toString(id)).getParameters();
        assertEquals(original.get(0), saved.get(0));
        assertEquals("default-token", saved.get(1).getDefaultValue());
        assertEquals("updated-token", saved.get(1).getValue());
        assertTrue(saved.get(1).isRequired());
        assertEquals("updated-default-password", saved.get(2).getDefaultValue());
        assertEquals("saved-password", saved.get(2).getValue());
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void invalidLaunchParametersRollBackServiceCreation() throws Exception {
        ObjectNode draft = (ObjectNode) objectMapper.readTree(configJson("无效参数回滚"));
        String code = "launch-rollback-" + java.util.UUID.randomUUID();
        draft.put("code", code);
        draft.put("deployType", "FREE_SCRIPT");
        draft.putObject("profile").putArray("parameters").addObject().put("name", "SHIPYARD_REJECTED");
        mockMvc.perform(post("/api/v2/configs").contentType("application/json").content(draft.toString()))
                .andExpect(status().isBadRequest());
        assertFalse(configService.getConfigByCode(code).isPresent());
    }

    @Test
    void configurationCrudAndListsUseTypedEnvelopes() throws Exception {
        long configId = createConfig();
        mockMvc.perform(get("/api/v2/configs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].id").value(configId))
                .andExpect(jsonPath("$.data[0].files").doesNotExist());
        mockMvc.perform(get("/api/v2/configs/{id}", configId))
                .andExpect(jsonPath("$.data.code").value("test-api"));
        mockMvc.perform(put("/api/v2/configs/{id}", configId)
                        .contentType("application/json").content(configJson("更新配置")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("更新配置"));
        mockMvc.perform(get("/api/v2/configs/{id}/files", configId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        mockMvc.perform(delete("/api/v2/configs/{id}", configId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").isEmpty());
        mockMvc.perform(get("/api/v2/configs/{id}", configId))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(404));
    }

    @Test
    void historyPaginationUsesDatabasePagesAndStableOrdering() throws Exception {
        long configId = createConfig();
        long firstId = addHistory("first", configId);
        addHistory("second", configId);
        long lastId = addHistory("third", configId);
        mockMvc.perform(post("/api/v2/configs/{id}/deployments/page", configId)
                        .contentType("application/json").content("{\"current\":1,\"size\":2}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items[0].id").value(lastId))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.current").value(1))
                .andExpect(jsonPath("$.data.size").value(2))
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.pages").value(2))
                .andExpect(jsonPath("$.data.hasMore").value(true));
        mockMvc.perform(post("/api/v2/configs/{id}/deployments/page", configId)
                        .contentType("application/json").content("{\"current\":2,\"size\":2}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].id").value(firstId))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.hasMore").value(false));
        mockMvc.perform(post("/api/v2/configs/{id}/deployments/page", configId)
                        .contentType("application/json").content("{\"current\":2147483647,\"size\":2}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(jsonPath("$.data.total").value(3));
        mockMvc.perform(get("/api/configs/{id}/deployments/page", configId).param("page", "1").param("size", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(firstId))
                .andExpect(jsonPath("$.hasMore").value(false)).andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void invalidRequestsUseEnvelopesWithOriginalHttpStatuses() throws Exception {
        long configId = createConfig();
        mockMvc.perform(post("/api/v2/configs/{id}/deployments/page", configId)
                        .contentType("application/json").content("{\"current\":0,\"size\":101}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").isString());
        mockMvc.perform(post("/api/v2/configs").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        mockMvc.perform(post("/api/v2/configs").contentType("application/json").content("{"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        mockMvc.perform(get("/api/v2/configs/not-a-number"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        mockMvc.perform(get("/api/v2/configs/{id}/deployments/page", configId))
                .andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.code").value(405))
                .andExpect(header().string("Allow", "POST"));
        mockMvc.perform(post("/api/v2/configs").contentType("text/plain").content("hello"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value(415));
        mockMvc.perform(post("/api/v2/deploy/async").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        mockMvc.perform(multipart("/api/v2/files"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void taskFailureAndSecurityStatusesKeepTheEnvelope() throws Exception {
        when(taskService.getTask("missing")).thenReturn(Optional.empty());
        mockMvc.perform(get("/api/v2/deploy/tasks/missing"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(404));
        doThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要登录"))
                .when(taskService).startDeployment(any(), any());
        mockMvc.perform(post("/api/v2/deploy/async").contentType("application/json")
                        .content("{\"fileId\":1,\"configId\":2}"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权部署"))
                .when(taskService).startDeployment(any(), any());
        mockMvc.perform(post("/api/v2/deploy/async").contentType("application/json")
                        .content("{\"fileId\":1,\"configId\":2}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        doThrow(new IllegalStateException("internal-details")).when(taskService).startDeployment(any(), any());
        mockMvc.perform(post("/api/v2/deploy/async").contentType("application/json")
                        .content("{\"fileId\":1,\"configId\":2}"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("服务处理失败，请稍后重试"));
    }

    @Test
    void asyncTasksAndPlatformSettingsSerializeTheirPayloads() throws Exception {
        DeploymentTaskStatus task = new DeploymentTaskStatus("async-task", 1L, 2L, "api.jar",
                "PENDING", 0, "等待发布", false, null, null);
        when(taskService.startDeployment(1L, 2L)).thenReturn(task);
        when(taskService.getTask("async-task")).thenReturn(Optional.of(task));
        when(taskService.recentTasks()).thenReturn(java.util.Collections.singletonList(task));
        when(taskService.exists("async-task")).thenReturn(true);
        when(taskService.logs("async-task")).thenReturn(java.util.Collections.singletonList(
                new com.windsoft.shipyard.dto.DeploymentLogEvent("async-task", "release-output", 0L)));
        mockMvc.perform(get("/api/v2/deploy/tasks"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].taskId").value("async-task"));
        mockMvc.perform(get("/api/v2/deploy/tasks/async-task/logs"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].line").value("release-output"));
        mockMvc.perform(get("/api/v2/deploy/tasks/missing/logs"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(404));

        mockMvc.perform(post("/api/v2/deploy/async").contentType("application/json")
                        .content("{\"fileId\":1,\"configId\":2}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.taskId").value("async-task"));
        mockMvc.perform(get("/api/v2/deploy/tasks/async-task"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("PENDING"));
        mockMvc.perform(get("/api/v2/platform-update/settings"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.artifactName").value("shipyard-server.jar"));
        mockMvc.perform(put("/api/v2/platform-update/settings").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        mockMvc.perform(post("/api/v2/test-pattern").contentType("application/json")
                        .content("{\"pattern\":\"[\",\"filename\":\"api.jar\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.match").value(false));
    }

    @Test
    void fileUploadsAndEmptyDeletesUseTheEnvelope() throws Exception {
        long configId = createConfig();
        String result = mockMvc.perform(multipart("/api/v2/files")
                        .file(new MockMultipartFile("file", "api.jar", "application/java-archive", new byte[] {1, 2, 3}))
                        .param("configId", Long.toString(configId)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.configId").value(configId)).andReturn().getResponse().getContentAsString();
        long fileId = objectMapper.readTree(result).path("data").path("id").asLong();
        mockMvc.perform(delete("/api/v2/files/{id}", fileId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").isEmpty());
        mockMvc.perform(get("/api/capabilities"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.managementApiVersion").value(2))
                .andExpect(jsonPath("$.releaseApiVersion").value(1)).andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void fileManagerListsServerEntriesThroughTheManagementApi() throws Exception {
        mockMvc.perform(get("/api/v2/file-manager/roots"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").isArray());
        mockMvc.perform(get("/api/v2/file-manager/entries").param("path", "target/test-data"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    void independentUpdateActivityUsesTypedEnvelopeAndRejectsForeignLogRecords() throws Exception {
        mockMvc.perform(get("/api/v2/platform-update/activity"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.startedAt").isNumber())
                .andExpect(jsonPath("$.data.serverTime").isNumber())
                .andExpect(jsonPath("$.data.records").isArray());
        mockMvc.perform(get("/api/v2/platform-update/logs").param("recordId", "task:foreign"))
                .andExpect(status().isNotFound());
    }

    @Test
    void platformConfigCannotBeEditedDeletedOrDeployedThroughBusinessEndpoints() throws Exception {
        String directory = java.nio.file.Paths.get("target/test-data/platform-private").toAbsolutePath().toString().replace("\\", "/");
        mockMvc.perform(put("/api/v2/platform-update/settings").contentType("application/json")
                .content("{\"artifactName\":\"shipyard-server.jar\",\"uploadDirectory\":\"" + directory + "\",\"startupCommand\":\"echo test\"}"))
                .andExpect(status().isOk());
        Long id = configService.getConfigByCode(com.windsoft.shipyard.service.PlatformUpdateSettingsService.CONFIG_CODE).get().getId();
        mockMvc.perform(get("/api/v2/configs/{id}", id)).andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v2/configs/{id}", id)).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v2/configs/{id}/files", id)).andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v2/deploy/async").contentType("application/json")
                .content("{\"fileId\":1,\"configId\":" + id + "}"))
                .andExpect(status().isBadRequest());
        assertTrue(configService.getConfigByCode(com.windsoft.shipyard.service.PlatformUpdateSettingsService.CONFIG_CODE).isPresent());
    }

    @Test
    void allRegisteredV2HandlersDeclareTheTypedEnvelope() {
        List<HandlerMethod> methods = handlerMapping.getHandlerMethods().values().stream()
                .filter(handler -> "com.windsoft.shipyard.controller.v2".equals(handler.getBeanType().getPackage().getName()))
                .collect(Collectors.toList());
        assertTrue(methods.stream().anyMatch(handler -> handler.getBeanType().getSimpleName().equals("DeploymentProjectController")));
        for (HandlerMethod handler : methods) {
            String returnType = handler.getMethod().getGenericReturnType().getTypeName();
            if (handler.getBeanType().getSimpleName().equals("ArtifactController")
                    && handler.getMethod().getName().equals("download")) {
                assertEquals("org.springframework.http.ResponseEntity<org.springframework.core.io.Resource>", returnType);
            } else {
                assertTrue(returnType.contains("com.windsoft.base.core.response.JsonResult<"), handler.toString());
            }
        }
    }

    private long createConfig() throws Exception {
        String response = mockMvc.perform(post("/api/v2/configs").contentType("application/json").content(configJson("测试配置")))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString();
        JsonNode body = objectMapper.readTree(response);
        return body.path("data").path("id").asLong();
    }

    private String configJson(String name) {
        return "{\"code\":\"test-api\",\"name\":\"" + name + "\",\"filePattern\":\".*\\\\.jar$\","
                + "\"command\":\"echo ready\",\"deployPath\":\"target/test-data/releases\","
                + "\"commandExecutor\":\"AUTO\",\"deployType\":\"BACKEND\"}";
    }

    private long addHistory(String deployId, long configId) {
        DeployHistory history = new DeployHistory();
        history.setDeployId(deployId);
        history.setFileId(1L);
        history.setConfigId(configId);
        history.setFileName("api.jar");
        history.setDeployTime(LocalDateTime.of(2026, 11, 15, 10, 0));
        history.setStatus("SUCCESS");
        historyMapper.insert(history);
        return history.getId();
    }
}
