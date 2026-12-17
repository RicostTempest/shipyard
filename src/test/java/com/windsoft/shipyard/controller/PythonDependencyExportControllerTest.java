package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.service.PythonDependencyExportService;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 完整和增量依赖异步下载接口的参数、归属、错误响应与附件协议回归
 */
class PythonDependencyExportControllerTest {
    @TempDir Path temp;
    private PythonDependencyExportService service;
    private MockMvc mvc;
    @BeforeEach void setup() {
        service=mock(PythonDependencyExportService.class);
        mvc=MockMvcBuilders.standaloneSetup(new PythonDependencyExportController(service)).setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test void startsExplicitIncrementalExportAndReturnsEnvelope() throws Exception {
        Map<String,Object> status=new LinkedHashMap<>();status.put("id","job");status.put("state","RUNNING");
        when(service.start(1L,2L,"DELTA",3L)).thenReturn(status);
        mvc.perform(post("/api/v2/configs/1/releases/2/dependency-exports").contentType("application/json").content("{\"mode\":\"DELTA\",\"baseReleaseId\":\"3\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.state").value("RUNNING"));
        verify(service).start(1L,2L,"DELTA",3L);
    }
    @Test void invalidBaselineAndCrossProjectStatusUseUniformErrors() throws Exception {
        when(service.start(eq(1L),eq(2L),eq("DELTA"),isNull())).thenThrow(new IllegalArgumentException("请选择前置版本"));
        mvc.perform(post("/api/v2/configs/1/releases/2/dependency-exports").contentType("application/json").content("{\"mode\":\"DELTA\"}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请选择前置版本"));
        when(service.status(9L,"job")).thenThrow(new IllegalArgumentException("任务不属于当前项目"));
        mvc.perform(get("/api/v2/configs/9/dependency-exports/job")).andExpect(status().isBadRequest());
    }
    @Test void completedBundleUsesAttachmentProtocol() throws Exception {
        byte[] bytes={80,75,3,4};Path file=temp.resolve("demo-full.zip");Files.write(file,bytes);
        when(service.download(1L,"job")).thenReturn(file);
        mvc.perform(get("/api/v2/configs/1/dependency-exports/job/download")).andExpect(status().isOk())
            .andExpect(content().contentType("application/zip")).andExpect(header().string("Cache-Control","no-store")).andExpect(content().bytes(bytes));
    }
}
