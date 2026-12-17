package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.dto.ProjectDeliveryModels.*;
import com.windsoft.shipyard.entity.*;
import com.windsoft.shipyard.service.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目交付端点的统一JSON响应、错误状态和二进制附件协议回归
 */
class ProjectDeliveryControllerTest {
    @TempDir Path temp;
    private ProjectSqlRepositoryService scripts;
    private ProjectReleaseService releases;
    private DatabaseExecutionService executor;
    private MockMvc mvc;
    @BeforeEach
    void setup() {
        scripts=mock(ProjectSqlRepositoryService.class); releases=mock(ProjectReleaseService.class); executor=mock(DatabaseExecutionService.class);
        mvc=MockMvcBuilders.standaloneSetup(new ProjectDeliveryController(scripts,releases,executor))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test
    void sqlAndReleaseListsUseEnvelopeAndStringSnowflakeIds() throws Exception {
        ProjectSqlScript script=new ProjectSqlScript(); script.setId(1234567890123456789L); script.setFileName("001.sql");
        ScriptView view=new ScriptView(); view.setScript(script);
        when(scripts.list(1L,"db",null,"demo")).thenReturn(Collections.singletonList(view));
        mvc.perform(get("/api/v2/configs/1/sql-scripts").param("connectionId","db").param("schema","demo"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].script.id").value("1234567890123456789"));
        when(releases.list(1L)).thenReturn(Collections.emptyList());
        mvc.perform(get("/api/v2/configs/1/releases")).andExpect(status().isOk()).andExpect(jsonPath("$.data").isArray());
        when(scripts.history(1L)).thenReturn(Collections.emptyList());
        mvc.perform(get("/api/v2/configs/1/sql-executions")).andExpect(status().isOk()).andExpect(jsonPath("$.data").isArray());
    }
    @Test
    void fileImportUsesMultipartAndReturnsEnvelopeWithoutAnyExecutionCall() throws Exception {
        ImportResult result=new ImportResult();result.setCode("demo");result.setConfigId(1L);result.setAddedScripts(2);
        when(releases.importFile(any())).thenReturn(result);
        mvc.perform(multipart("/api/v2/projects/import").file(new MockMultipartFile("file","demo.json","application/json","{}".getBytes())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.code").value("demo"))
                .andExpect(jsonPath("$.data.addedScripts").value(2));
        verifyNoInteractions(executor,scripts);
    }
    @Test
    void zipReviewAndConfirmationUseTheSameBrowserSession() throws Exception {
        MockHttpSession session = new MockHttpSession();
        ImportPreview preview = new ImportPreview();
        preview.setTicket("review");
        ImportResult result = new ImportResult();
        result.getScriptIds().put("001.sql", "1234567890123456789");
        when(releases.previewImport(any(), eq(session.getId()))).thenReturn(preview);
        when(releases.previewImportScript("review", session.getId(), "001.sql")).thenReturn("SELECT 1;");
        when(releases.confirmImport(eq("review"), eq(session.getId()), any())).thenReturn(result);
        mvc.perform(multipart("/api/v2/projects/import/previews")
                        .file(new MockMultipartFile("file", "demo.zip", "application/zip", new byte[] {80, 75}))
                        .session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.ticket").value("review"));
        mvc.perform(get("/api/v2/projects/import/previews/review/scripts").session(session).param("name", "001.sql"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("SELECT 1;"));
        mvc.perform(post("/api/v2/projects/import/previews/review/confirm").session(session)
                        .contentType("application/json").content("{\"parameterValues\":{\"PORT\":\"8210\"}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.scriptIds['001.sql']").value("1234567890123456789"));
        verify(releases).confirmImport(eq("review"), eq(session.getId()),
                argThat(input -> "8210".equals(input.getParameterValues().get("PORT"))));
        mvc.perform(delete("/api/v2/projects/import/previews/review").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        verify(releases).discardImport("review", session.getId());
        verifyNoInteractions(executor, scripts);
    }
    @Test
    void validationErrorsAndMissingMultipartUseTheSameEnvelope() throws Exception {
        when(scripts.submit(eq(1L),any())).thenThrow(new IllegalArgumentException("执行前必须确认数据库目标"));
        mvc.perform(post("/api/v2/configs/1/sql-executions").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400)).andExpect(jsonPath("$.message").value("执行前必须确认数据库目标"));
        mvc.perform(multipart("/api/v2/projects/import")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
    }
    @Test
    void releaseDeletionUsesProjectScopedEndpointAndJsonEnvelope() throws Exception {
        mvc.perform(delete("/api/v2/configs/1/releases/2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        verify(releases).delete(1L,2L);
        verifyNoInteractions(scripts,executor);
        doThrow(new IllegalArgumentException("版本不存在于当前服务")).when(releases).delete(1L,3L);
        mvc.perform(delete("/api/v2/configs/1/releases/3"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("版本不存在于当前服务"));
    }
    @Test
    void zipDownloadUsesAttachmentProtocolAndNeverWrapsBytesInJson() throws Exception {
        byte[] bytes={80,75,3,4};Path file=temp.resolve("demo-1.zip");Files.write(file,bytes);
        when(releases.download(1L,2L)).thenReturn(file);
        mvc.perform(get("/api/v2/configs/1/releases/2/download")).andExpect(status().isOk())
                .andExpect(content().contentType("application/zip")).andExpect(header().string("Content-Disposition",org.hamcrest.Matchers.containsString("attachment")))
                .andExpect(header().string("Cache-Control","no-store")).andExpect(content().bytes(bytes));
    }
}
