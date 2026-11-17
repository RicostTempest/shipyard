package com.windsoft.shipyard.controller;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 运行接口鉴权、错误响应与输入校验回归
 */
class ProjectRuntimeControllerTest {
    private ProjectRuntimeService service;
    private ProjectRuntimeController controller;
    private MockMvc mvc;
    @BeforeEach void setup() {
        service=mock(ProjectRuntimeService.class);controller=new ProjectRuntimeController(service);
        ReflectionTestUtils.setField(controller,"configuredToken","test-secret");
        mvc=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test void requiresTokenBeforeInspectingAnyRuntime() throws Exception {
        mvc.perform(get("/api/v2/configs/1/runtime")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));verifyNoInteractions(service);
    }
    @Test void unconfiguredTokenDisablesFeature() throws Exception {
        ReflectionTestUtils.setField(controller,"configuredToken","");
        mvc.perform(post("/api/v2/configs/1/runtime/stop").header("X-Runtime-Token","anything")).andExpect(status().isServiceUnavailable());verifyNoInteractions(service);
    }
    @Test void successfulStatusUsesEnvelope() throws Exception {
        ProjectRuntimeStatus result=new ProjectRuntimeStatus();result.setState("RUNNING");result.setHealth("UNKNOWN");when(service.status(1L)).thenReturn(result);
        mvc.perform(get("/api/v2/configs/1/runtime").header("X-Runtime-Token","test-secret")).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.state").value("RUNNING"));
    }
    @Test void malformedBindingRejected() throws Exception {
        mvc.perform(put("/api/v2/configs/1/runtime").header("X-Runtime-Token","test-secret").contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"PROCESS\",\"runtimeId\":\"\"}")).andExpect(status().isBadRequest());verifyNoInteractions(service);
    }
    @Test void startsStopsAndUnbindsOnlyAuthorizedProject() throws Exception {
        mvc.perform(post("/api/v2/configs/1/runtime/start").header("X-Runtime-Token","test-secret")).andExpect(status().isOk());verify(service).start(1L);
        mvc.perform(post("/api/v2/configs/1/runtime/stop").header("X-Runtime-Token","test-secret")).andExpect(status().isOk());verify(service).stop(1L);
        mvc.perform(delete("/api/v2/configs/1/runtime").header("X-Runtime-Token","test-secret")).andExpect(status().isOk());verify(service).unbind(1L);
    }
    @Test void disabledControlsAreRejectedByApiNotJustButtons() throws Exception {
        org.mockito.Mockito.when(service.start(1L)).thenThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"未识别实例，启停禁用"));
        org.mockito.Mockito.when(service.stop(1L)).thenThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"未识别实例，启停禁用"));
        mvc.perform(post("/api/v2/configs/1/runtime/start").header("X-Runtime-Token","test-secret")).andExpect(status().isConflict());
        mvc.perform(post("/api/v2/configs/1/runtime/stop").header("X-Runtime-Token","test-secret")).andExpect(status().isConflict());
    }

}
