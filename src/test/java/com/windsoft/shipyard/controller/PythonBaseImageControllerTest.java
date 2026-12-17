package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.service.PythonBaseImageService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 基础镜像接口的统一响应、导入任务及二进制附件协议验证
 */
class PythonBaseImageControllerTest {
    private static final String ROOT = "/api/v2/project-settings/python/base-images";
    @TempDir Path temp;
    private PythonBaseImageService service;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        service = mock(PythonBaseImageService.class);
        mvc = MockMvcBuilders.standaloneSetup(new PythonBaseImageController(service)).setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test
    void returnsUniformJsonForInspectionExportImportAndTaskQueries() throws Exception {
        when(service.inspect(null)).thenReturn(Collections.singletonMap("present", false));
        when(service.environment()).thenReturn(Collections.singletonMap("composeVersion", "5.8.0"));
        when(service.startExport("local/runtime:v2")).thenReturn(Collections.singletonMap("state", "RUNNING"));
        when(service.startImport(eq("local/runtime:v2"), any())).thenReturn(Collections.singletonMap("state", "RUNNING"));
        when(service.list()).thenReturn(Collections.singletonList(Collections.singletonMap("id", "one")));
        when(service.status("one")).thenReturn(Collections.singletonMap("state", "SUCCESS"));
        mvc.perform(get(ROOT)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.present").value(false));
        mvc.perform(get(ROOT + "/environment")).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.composeVersion").value("5.8.0"));
        mvc.perform(post(ROOT + "/exports").param("image", "local/runtime:v2")).andExpect(jsonPath("$.data.state").value("RUNNING"));
        mvc.perform(multipart(ROOT + "/imports").file(new MockMultipartFile("file", "image.tar", "application/octet-stream", new byte[] {1})).param("image", "local/runtime:v2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("RUNNING"));
        mvc.perform(get(ROOT + "/tasks")).andExpect(jsonPath("$.data[0].id").value("one"));
        mvc.perform(get(ROOT + "/tasks/one")).andExpect(jsonPath("$.data.state").value("SUCCESS"));
    }

    @Test
    void streamsAttachmentAndKeepsErrorsInEnvelope() throws Exception {
        Path archive = temp.resolve("image.tar");
        byte[] binary = new byte[] {0, 1, 2, 3, (byte) 255};
        Files.write(archive, binary);
        when(service.download("done")).thenReturn(archive);
        when(service.download("missing")).thenThrow(new IllegalArgumentException("镜像任务已过期"));
        mvc.perform(get(ROOT + "/tasks/done/download")).andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=python-base-image.tar"))
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(content().bytes(binary));
        mvc.perform(get(ROOT + "/tasks/missing/download")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
    }
}
