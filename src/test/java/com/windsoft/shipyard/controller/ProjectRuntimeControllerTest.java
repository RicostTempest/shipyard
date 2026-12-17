package com.windsoft.shipyard.controller;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import com.windsoft.shipyard.service.DeploymentTaskService;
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
    private DeploymentTaskService tasks;
    private ProjectRuntimeController controller;
    private MockMvc mvc;
    @BeforeEach void setup() {
        service=mock(ProjectRuntimeService.class);
        when(service.status(1L)).thenReturn(new ProjectRuntimeStatus());
        tasks=mock(DeploymentTaskService.class);
        controller=new ProjectRuntimeController(service,tasks);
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

    @Test void delegatesArtifactStartAndRestartToTheDeploymentQueue() throws Exception {
        ProjectRuntimeStatus stopped = new ProjectRuntimeStatus();
        stopped.setState("STOPPED");
        stopped.setArtifactFileId(7L);
        stopped.setArtifactName("demo.tar");
        when(service.status(1L)).thenReturn(stopped);
        DeploymentTaskStatus task = new DeploymentTaskStatus();
        task.setTaskId("artifact-launch");
        when(tasks.startArtifactLaunch(1L, false)).thenReturn(task);
        when(tasks.startArtifactLaunch(1L, true)).thenReturn(task);
        mvc.perform(post("/api/v2/configs/1/runtime/restart")).andExpect(status().isUnauthorized());
        verifyNoInteractions(tasks);
        mvc.perform(post("/api/v2/configs/1/runtime/start").header("X-Runtime-Token","test-secret"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.launchTask.taskId").value("artifact-launch"));
        mvc.perform(post("/api/v2/configs/1/runtime/restart").header("X-Runtime-Token","test-secret"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.taskId").value("artifact-launch"));
        verify(service, never()).start(1L);
    }

    @Test void healthSettingsHaveAnIndependentAuthenticatedEndpoint() throws Exception {
        mvc.perform(put("/api/v2/configs/1/runtime/health").contentType(MediaType.APPLICATION_JSON)
                .content("{\"healthUrl\":\"http://127.0.0.1:18120/ready\"}"))
                .andExpect(status().isUnauthorized());verifyNoInteractions(service);
        mvc.perform(put("/api/v2/configs/1/runtime/health").header("X-Runtime-Token","test-secret")
                .contentType(MediaType.APPLICATION_JSON).content("{\"healthUrl\":\"http://127.0.0.1:18120/ready\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        verify(service).configureMonitoring(eq(1L),argThat(request -> "http://127.0.0.1:18120/ready".equals(request.getHealthUrl()) && request.getLogPath() == null));verify(service,never()).bind(anyLong(),any());
    }


    @Test void projectLogsRequireAuthenticationAndReturnStandardEnvelope() throws Exception {
        mvc.perform(get("/api/v2/configs/1/runtime/logs")).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
        when(service.logs(1L)).thenReturn(new com.windsoft.shipyard.dto.LogTailSnapshot("service.log", "/srv/service.log", "FILE", "ready", false, 1));
        mvc.perform(get("/api/v2/configs/1/runtime/logs").header("X-Runtime-Token", "test-secret"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.source").value("FILE")).andExpect(jsonPath("$.data.content").value("ready"));
    }

    @Test void monitoringSavesLogPathWithoutBindingOrStartingService() throws Exception {
        mvc.perform(put("/api/v2/configs/1/runtime/health").header("X-Runtime-Token", "test-secret")
                .contentType(MediaType.APPLICATION_JSON).content("{\"healthUrl\":\"\",\"logPath\":\"/srv/service.log\"}"))
                .andExpect(status().isOk());
        verify(service).configureMonitoring(eq(1L), argThat(request -> "/srv/service.log".equals(request.getLogPath())));
        verify(service, never()).bind(anyLong(), any()); verify(service, never()).start(anyLong()); verify(service, never()).stop(anyLong());
    }
    @Test void logTimeQueriesRequireAuthenticationAndValidPayload() throws Exception {
        String body="{\"since\":\"2026-11-19T10:00:00+08:00\",\"until\":\"2026-11-19T11:00:00+08:00\"}";
        mvc.perform(post("/api/v2/configs/1/runtime/logs/query").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(service);
        when(service.queryLogs(eq(1L),any())).thenReturn(new com.windsoft.shipyard.dto.ProjectLogPage());
        mvc.perform(post("/api/v2/configs/1/runtime/logs/query").header("X-Runtime-Token","test-secret")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andExpect(jsonPath("$.data.lines").isArray());
        mvc.perform(post("/api/v2/configs/1/runtime/logs/query").header("X-Runtime-Token","test-secret")
                .contentType(MediaType.APPLICATION_JSON).content("{\"since\":\"\",\"until\":\"\",\"limit\":501}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
    }
}
