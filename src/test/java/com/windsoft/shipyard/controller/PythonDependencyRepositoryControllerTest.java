package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.service.PythonDependencyRepository;
import com.windsoft.shipyard.service.PythonDependencyCheckService;
import com.windsoft.shipyard.service.PythonDependencyMigrationService;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证仓库业务响应、上传错误、异步检测请求和二进制下载协议
 */
class PythonDependencyRepositoryControllerTest {
    @TempDir Path temporary;
    PythonDependencyRepository repository;
    PythonDependencyCheckService checks;
    PythonDependencyMigrationService migrations;
    MockMvc mvc;
    com.windsoft.shipyard.service.ConsoleAuthService auth = mock(com.windsoft.shipyard.service.ConsoleAuthService.class);
    @BeforeEach void setup() {
        repository = mock(PythonDependencyRepository.class); checks = mock(PythonDependencyCheckService.class); migrations = mock(PythonDependencyMigrationService.class);
        mvc = MockMvcBuilders.standaloneSetup(new PythonDependencyRepositoryController(repository, checks, migrations, auth)).setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test void limitsCatalogScanToAdministrators() throws Exception {
        com.windsoft.shipyard.dto.ConsoleSession session = new com.windsoft.shipyard.dto.ConsoleSession();
        when(auth.current(any())).thenReturn(session);
        session.setAuthenticated(true);
        session.setUsername("operator");
        String url = "/api/v2/dependency-repository/catalog/rebuild";
        mvc.perform(post(url)).andExpect(status().isForbidden());
        verify(repository, never()).rebuildCatalog();
        session.setUsername("admin");
        when(repository.rebuildCatalog()).thenReturn(Collections.singletonMap("files", 2));
        mvc.perform(post(url)).andExpect(status().isOk()).andExpect(jsonPath("$.data.files").value(2));
    }

    @Test void pipActionsRequireRealAdminAndPreventCaching() throws Exception {
        com.windsoft.shipyard.dto.ConsoleSession session = new com.windsoft.shipyard.dto.ConsoleSession();
        when(auth.current(any())).thenReturn(session);
        String url = "/api/v2/dependency-repository/pip/enable";
        mvc.perform(post(url)).andExpect(status().isForbidden());
        session.setAuthenticated(true);
        session.setUsername("operator");
        mvc.perform(post(url)).andExpect(status().isForbidden());
        verify(repository, never()).managePip(anyString());
        session.setUsername("admin");
        when(repository.managePip("enable")).thenReturn(Collections.singletonMap("pipEnabled", true));
        mvc.perform(post(url)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.pipEnabled").value(true));
    }

    @Test void repositoryStatusUsesUnifiedBusinessEnvelope() throws Exception {
        when(repository.overview()).thenReturn(Collections.singletonMap("configured", false));
        mvc.perform(get("/api/v2/dependency-repository/settings")).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.configured").value(false));
    }
    @Test void rejectsUnsafeUploadsWithBusinessErrors() throws Exception {
        when(repository.upload(any())).thenThrow(new IllegalArgumentException("依赖归档格式损坏"));
        mvc.perform(multipart("/api/v2/dependency-repository/packages").file(new MockMultipartFile("file", "bad.whl", "application/octet-stream", new byte[]{1})))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("依赖归档格式损坏"));
    }
    @Test void submitsChosenVersionAndImageAndRejectsMissingIdentifiers() throws Exception {
        when(checks.start(1L, 2L, "runtime:test")).thenReturn(Collections.singletonMap("state", "RUNNING"));
        mvc.perform(post("/api/v2/dependency-repository/checks").contentType("application/json").content("{\"configId\":\"1\",\"releaseId\":\"2\",\"image\":\"runtime:test\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("RUNNING"));
        mvc.perform(post("/api/v2/dependency-repository/checks").contentType("application/json").content("{}"))
            .andExpect(status().isBadRequest());
    }
    @Test void binaryDownloadsRemainAttachmentsWithoutJsonWrapping() throws Exception {
        Path file = temporary.resolve("demo-1.0-py3-none-any.whl"); byte[] bytes = {80, 75, 3, 4}; Files.write(file, bytes);
        when(repository.download("package-id")).thenReturn(file);
        mvc.perform(get("/api/v2/dependency-repository/packages/package-id/download")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store")).andExpect(content().bytes(bytes));
    }
    @Test void submitsAndListsBackgroundCacheMigrations() throws Exception {
        when(migrations.start("runtime:test")).thenReturn(Collections.singletonMap("state", "RUNNING"));
        mvc.perform(post("/api/v2/dependency-repository/migrations").contentType("application/json").content("{\"image\":\"runtime:test\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("RUNNING"));
        when(migrations.list()).thenReturn(Collections.singletonList(Collections.singletonMap("state", "SUCCESS")));
        mvc.perform(get("/api/v2/dependency-repository/migrations")).andExpect(status().isOk()).andExpect(jsonPath("$.data[0].state").value("SUCCESS"));
    }
}
