package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.DeploymentTask;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeploymentTaskMapper;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.UploadedFileService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 异步部署任务持久化与断线查询测试
 */
class DeploymentTaskServiceImplTest {

    private DeploymentTaskServiceImpl service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    void getTaskFallsBackToPersistedInterruptedState() {
        DeploymentTaskMapper mapper = mock(DeploymentTaskMapper.class);
        DeploymentTask task = new DeploymentTask();
        task.setTaskId("task-1");
        task.setFileId(1L);
        task.setConfigId(2L);
        task.setFileName("frontend.zip");
        task.setState("INTERRUPTED");
        task.setProgress(100);
        task.setMessage("平台重启导致任务中断");
        task.setError("平台重启导致任务中断");
        when(mapper.selectById("task-1")).thenReturn(task);
        service = new DeploymentTaskServiceImpl(
                mock(DeployHistoryService.class),
                mock(UploadedFileService.class),
                mapper
        );

        DeploymentTaskStatus status = service.getTask("task-1").orElseThrow(AssertionError::new);

        assertEquals("INTERRUPTED", status.getState());
        assertTrue(status.isCompleted());
    }

    @Test
    void startDeploymentPersistsInitialAndTerminalStates() throws Exception {
        DeployHistoryService historyService = mock(DeployHistoryService.class);
        UploadedFileService fileService = mock(UploadedFileService.class);
        DeploymentTaskMapper mapper = mock(DeploymentTaskMapper.class);
        UploadedFile file = new UploadedFile();
        file.setId(1L);
        file.setName("frontend.zip");
        when(fileService.getFileById(1L)).thenReturn(Optional.of(file));
        when(mapper.insert(any(DeploymentTask.class))).thenReturn(1);
        when(mapper.updateById(any(DeploymentTask.class))).thenReturn(1);
        DeployHistory history = new DeployHistory();
        history.setId(9L);
        when(historyService.createDeployment(eq(1L), eq(2L), any(), any(), eq(""))).thenReturn(history);
        service = new DeploymentTaskServiceImpl(historyService, fileService, mapper);

        DeploymentTaskStatus initial = service.startDeployment(1L, 2L);
        DeploymentTaskStatus completed = waitForCompletion(initial.getTaskId());

        assertEquals("SUCCESS", completed.getState());
        assertEquals(9L, completed.getDeploymentId());
        verify(mapper).insert(any(DeploymentTask.class));
        verify(mapper, atLeastOnce()).updateById(any(DeploymentTask.class));
    }

    @Test
    void startDeploymentCarriesResolvedArgumentsAcrossAsyncBoundary() throws Exception {
        DeployHistoryService historyService = mock(DeployHistoryService.class);
        UploadedFileService fileService = mock(UploadedFileService.class);
        DeploymentTaskMapper mapper = mock(DeploymentTaskMapper.class);
        UploadedFile file = new UploadedFile();
        file.setId(1L);
        file.setName("frontend.zip");
        when(fileService.getFileById(1L)).thenReturn(Optional.of(file));
        when(mapper.insert(any(DeploymentTask.class))).thenReturn(1);
        when(mapper.updateById(any(DeploymentTask.class))).thenReturn(1);
        DeployHistory history = new DeployHistory();
        history.setId(9L);
        when(historyService.createDeployment(eq(1L), eq(2L), any(), any(), eq("--port 18120 -- python main.py all"))).thenReturn(history);
        service = new DeploymentTaskServiceImpl(historyService, fileService, mapper);

        DeploymentTaskStatus initial = service.startDeployment(1L, 2L, "--port 18120 -- python main.py all");
        DeploymentTaskStatus completed = waitForCompletion(initial.getTaskId());

        assertEquals("SUCCESS", completed.getState());
        verify(historyService).createDeployment(eq(1L), eq(2L), any(), any(), eq("--port 18120 -- python main.py all"));
        assertEquals(9L, completed.getDeploymentId());
        verify(mapper).insert(any(DeploymentTask.class));
        verify(mapper, atLeastOnce()).updateById(any(DeploymentTask.class));
    }

    private DeploymentTaskStatus waitForCompletion(String taskId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline) {
            DeploymentTaskStatus status = service.getTask(taskId).orElseThrow(AssertionError::new);
            if (status.isCompleted()) {
                return status;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("Deployment task did not finish in time");
    }
}
