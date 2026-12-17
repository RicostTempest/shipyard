package com.windsoft.shipyard.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.DatabaseModels.*;
import com.windsoft.shipyard.service.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.Collections;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 数据库管理统一响应、强制登录和 SQL 提交接口契约测试
 */
class DatabaseControllerTest {
    private MockMvc mvc;
    private DatabaseConnectionService connections;
    private DatabaseExecutionService execution;
    @BeforeEach void setup() {
        connections = mock(DatabaseConnectionService.class); execution = mock(DatabaseExecutionService.class);
        mvc = MockMvcBuilders.standaloneSetup(new DatabaseController(connections, execution)).setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test void anonymousEndpointsAreClosedEvenWithoutAuthFilter() throws Exception {
        mvc.perform(get("/api/v2/databases")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        mvc.perform(post("/api/v2/databases/executions").contentType("application/json").content("{\"confirmed\":true}")).andExpect(status().isUnauthorized());
        verifyNoInteractions(connections, execution);
    }
    @Test void connectionListingUsesEnvelopeAndNeverReturnsPassword() throws Exception {
        ConnectionView v = new ConnectionView(); v.setId("test"); v.setPasswordSet(true); when(connections.list()).thenReturn(Collections.singletonList(v));
        mvc.perform(get("/api/v2/databases").requestAttr(ConsoleIdentity.AUTHENTICATED, true)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data[0].passwordSet").value(true)).andExpect(jsonPath("$.data[0].password").doesNotExist());
    }
    @Test void scriptPreviewAndExecutionUseNormalizedRoutes() throws Exception {
        ScriptPreview preview = new ScriptPreview(); preview.setName("release.sql"); preview.setHash("snapshot"); when(execution.preview("/opt/release.sql")).thenReturn(preview);
        mvc.perform(get("/api/v2/databases/scripts/preview").requestAttr(ConsoleIdentity.AUTHENTICATED, true).param("path", "/opt/release.sql")).andExpect(status().isOk()).andExpect(jsonPath("$.data.hash").value("snapshot"));
        ExecutionView job = new ExecutionView(); job.setId("job"); when(execution.submit(any())).thenReturn(job);
        mvc.perform(post("/api/v2/databases/executions").requestAttr(ConsoleIdentity.AUTHENTICATED, true).contentType("application/json").content("{\"connectionId\":\"test\",\"sql\":\"SELECT 1\",\"confirmed\":true}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value("job"));
    }
    @Test void invalidInputReturnsBusinessErrorRatherThanRawDriverException() throws Exception {
        when(connections.save(isNull(), any())).thenThrow(new IllegalArgumentException("主机无效"));
        mvc.perform(post("/api/v2/databases").requestAttr(ConsoleIdentity.AUTHENTICATED, true).contentType("application/json").content("{}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("主机无效"));
    }
    @Test void postgresRoutesCarryTargetAndRequireAuthentication() throws Exception {
        mvc.perform(get("/api/v2/databases/pg/databases")).andExpect(status().isUnauthorized()); verifyNoInteractions(connections);
        DatabaseView catalogs = new DatabaseView(); catalogs.setDatabases(java.util.Arrays.asList("primary", "knowledge")); catalogs.setDefaultDatabase("primary");
        when(connections.databases("pg")).thenReturn(catalogs);
        mvc.perform(get("/api/v2/databases/pg/databases").requestAttr(ConsoleIdentity.AUTHENTICATED, true))
            .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.databases[1]").value("knowledge"));
        SchemaView schemas = new SchemaView(); schemas.setDefaultSchema("app"); schemas.setDatabase("knowledge"); when(connections.schemas("pg", "knowledge")).thenReturn(schemas);
        mvc.perform(get("/api/v2/databases/pg/schemas").param("database", "knowledge").requestAttr(ConsoleIdentity.AUTHENTICATED, true))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.database").value("knowledge")); verify(connections).schemas("pg", "knowledge");
    }

    @Test void executionContractPreservesIndependentDatabaseAndSchema() throws Exception {
        when(execution.submit(any())).thenReturn(new ExecutionView());
        mvc.perform(post("/api/v2/databases/executions").requestAttr(ConsoleIdentity.AUTHENTICATED, true).contentType("application/json")
            .content("{\"connectionId\":\"pg\",\"database\":\"knowledge\",\"schema\":\"public\",\"sql\":\"SELECT 1\",\"confirmed\":true}"))
            .andExpect(status().isOk());
        verify(execution).submit(argThat(input -> "knowledge".equals(input.getDatabase()) && "public".equals(input.getSchema())));
    }

}
