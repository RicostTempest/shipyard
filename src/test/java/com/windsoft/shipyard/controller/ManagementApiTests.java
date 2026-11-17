package com.windsoft.shipyard.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        "app.database.require-existing=false",
        "spring.datasource.url=jdbc:sqlite:target/test-data/management-api-tests.db",
        "app.upload-dir=target/test-data/management-api-uploads"
})
@AutoConfigureMockMvc
@Transactional(rollbackFor = Exception.class)
class ManagementApiTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DeployHistoryMapper historyMapper;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @MockBean
    private DeploymentTaskService taskService;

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
    void allRegisteredV2HandlersDeclareTheTypedEnvelope() {
        List<HandlerMethod> methods = handlerMapping.getHandlerMethods().values().stream()
                .filter(handler -> "com.windsoft.shipyard.controller.v2".equals(handler.getBeanType().getPackage().getName()))
                .collect(Collectors.toList());
        assertEquals(19, methods.size());
        for (HandlerMethod handler : methods) {
            assertTrue(handler.getMethod().getGenericReturnType().getTypeName()
                    .contains("com.windsoft.base.core.response.JsonResult<"), handler.toString());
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
