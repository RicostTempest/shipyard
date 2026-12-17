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
        task.setCreateTime(java.time.LocalDateTime.of(2026, 11, 20, 10, 12, 30));
        task.setFinishTime(java.time.LocalDateTime.of(2026, 11, 20, 10, 14, 0));
        task.setProgress(100);
        task.setMessage("平台重启导致任务中断");
        task.setError("平台重启导致任务中断");
        when(mapper.selectById("task-1")).thenReturn(task);
        service = new DeploymentTaskServiceImpl(
                mock(DeployHistoryService.class),
                mock(UploadedFileService.class),
                mapper, mock(com.windsoft.shipyard.service.DeploymentAdmissionService.class)
        );

        DeploymentTaskStatus status = service.getTask("task-1").orElseThrow(AssertionError::new);

        assertEquals("INTERRUPTED", status.getState());
        assertEquals(task.getCreateTime().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(), status.getCreatedAt());
        assertEquals(task.getFinishTime().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(), status.getFinishedAt());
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
        service = new DeploymentTaskServiceImpl(historyService, fileService, mapper, mock(com.windsoft.shipyard.service.DeploymentAdmissionService.class));

        DeploymentTaskStatus initial = service.startDeployment(1L, 2L);
        DeploymentTaskStatus completed = waitForCompletion(initial.getTaskId());

        assertEquals("SUCCESS", completed.getState());
        assertTrue(initial.getCreatedAt() > 0);
        assertTrue(completed.getFinishedAt() >= initial.getCreatedAt());
        assertEquals(9L, completed.getDeploymentId());
        verify(mapper).insert(any(DeploymentTask.class));
        verify(mapper, atLeastOnce()).updateById(any(DeploymentTask.class));
    }

    @Test
    void artifactLaunchRechecksTheRememberedFileAndDoesNotPublishAnotherVersion() throws Exception {
        DeployHistoryService historyService = mock(DeployHistoryService.class);
        UploadedFileService files = mock(UploadedFileService.class);
        DeploymentTaskMapper mapper = mock(DeploymentTaskMapper.class);
        com.windsoft.shipyard.service.ProjectRuntimeService runtime = mock(com.windsoft.shipyard.service.ProjectRuntimeService.class);
        when(runtime.artifactForLaunch(2L, true)).thenReturn(7L);
        UploadedFile file = new UploadedFile();
        file.setId(7L);
        file.setName("remembered.tar");
        when(files.getFileById(7L)).thenReturn(Optional.of(file));
        when(mapper.insert(any(DeploymentTask.class))).thenReturn(1);
        when(mapper.updateById(any(DeploymentTask.class))).thenReturn(1);
        service = new DeploymentTaskServiceImpl(historyService, files, mapper, mock(com.windsoft.shipyard.service.DeploymentAdmissionService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "runtimeService", runtime);
        DeploymentTaskStatus queued = service.startArtifactLaunch(2L, true);
        assertEquals("remembered.tar", queued.getFileName());
        DeploymentTaskStatus result = waitForCompletion(queued.getTaskId());
        assertEquals("SUCCESS", result.getState());
        assertEquals("当前资源包已启动", result.getMessage());
        org.junit.jupiter.api.Assertions.assertNull(result.getDeploymentId());
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(runtime, historyService);
        order.verify(runtime).prepareArtifactLaunch(2L, 7L, true);
        order.verify(historyService).launchCurrentArtifact(eq(7L), eq(2L), any(), any());
        order.verifyNoMoreInteractions();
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
        service = new DeploymentTaskServiceImpl(historyService, fileService, mapper, mock(com.windsoft.shipyard.service.DeploymentAdmissionService.class));

        DeploymentTaskStatus initial = service.startDeployment(1L, 2L, "--port 18120 -- python main.py all");
        DeploymentTaskStatus completed = waitForCompletion(initial.getTaskId());

        assertEquals("SUCCESS", completed.getState());
        verify(historyService).createDeployment(eq(1L), eq(2L), any(), any(), eq("--port 18120 -- python main.py all"));
        assertEquals(9L, completed.getDeploymentId());
        verify(mapper).insert(any(DeploymentTask.class));
        verify(mapper, atLeastOnce()).updateById(any(DeploymentTask.class));
    }

    @Test
    void queuedDeploymentsExecuteSeriallyInSubmissionOrder() throws Exception {
        DeployHistoryService historyService = mock(DeployHistoryService.class);
        UploadedFileService fileService = mock(UploadedFileService.class);
        DeploymentTaskMapper mapper = mock(DeploymentTaskMapper.class);
        UploadedFile file = new UploadedFile();
        file.setName("queued.jar");
        when(fileService.getFileById(any())).thenReturn(Optional.of(file));
        when(mapper.insert(any(DeploymentTask.class))).thenReturn(1);
        when(mapper.updateById(any(DeploymentTask.class))).thenReturn(1);
        java.util.concurrent.CountDownLatch firstStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);
        java.util.List<Long> order = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(historyService.createDeployment(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            order.add(id);
            if (id.equals(1L)) {
                firstStarted.countDown();
                assertTrue(releaseFirst.await(2, java.util.concurrent.TimeUnit.SECONDS));
            }
            DeployHistory history = new DeployHistory();
            history.setId(id);
            return history;
        });
        service = new DeploymentTaskServiceImpl(historyService, fileService, mapper, mock(com.windsoft.shipyard.service.DeploymentAdmissionService.class));
        DeploymentTaskStatus first = service.startDeployment(1L, 2L);
        assertTrue(firstStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));
        DeploymentTaskStatus second = service.startDeployment(2L, 2L);
        DeploymentTaskStatus third = service.startDeployment(3L, 2L);
        assertEquals("PENDING", service.getTask(second.getTaskId()).get().getState());
        assertEquals("PENDING", service.getTask(third.getTaskId()).get().getState());
        assertEquals(java.util.Collections.singletonList(1L), order);
        releaseFirst.countDown();
        waitForCompletion(first.getTaskId());
        waitForCompletion(second.getTaskId());
        waitForCompletion(third.getTaskId());
        assertEquals(java.util.Arrays.asList(1L, 2L, 3L), order);
    }

    @Test
    void logsRecoverPersistedHistoryAndRejectUnknownTasks() {
        DeployHistoryService historyService = mock(DeployHistoryService.class);
        UploadedFileService fileService = mock(UploadedFileService.class);
        DeploymentTaskMapper mapper = mock(DeploymentTaskMapper.class);
        DeploymentTask task = new DeploymentTask();
        task.setTaskId("persisted");
        task.setState("SUCCESS");
        task.setDeploymentId(9L);
        when(mapper.selectById("persisted")).thenReturn(task);
        DeployHistory history = new DeployHistory();
        history.setLogPath("restored command output");
        when(historyService.getDeploymentById(9L)).thenReturn(Optional.of(history));
        service = new DeploymentTaskServiceImpl(historyService, fileService, mapper, mock(com.windsoft.shipyard.service.DeploymentAdmissionService.class));
        assertEquals("restored command output", service.logs("persisted").get(0).getLine());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> service.logs("missing"));
    }

    @Test
    void queriesActiveTasksAndThirtyMinuteHistoryWithoutFiveRecordLimit() {
        DeployHistoryService historyService = mock(DeployHistoryService.class);
        UploadedFileService fileService = mock(UploadedFileService.class);
        DeploymentTaskMapper mapper = mock(DeploymentTaskMapper.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), "recent-tasks-test"),
                DeploymentTask.class);
        DeploymentTask active = new DeploymentTask();
        active.setTaskId("running");
        active.setState("RUNNING");
        java.util.List<DeploymentTask> completed = new java.util.ArrayList<>();
        for (int index = 0; index < 6; index++) {
            DeploymentTask task = new DeploymentTask();
            task.setTaskId("completed-" + index);
            task.setState("SUCCESS");
            completed.add(task);
        }
        long before = System.currentTimeMillis() - java.util.concurrent.TimeUnit.MINUTES.toMillis(30);
        org.mockito.Mockito.doAnswer(invocation -> {
            com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<DeploymentTask> query = invocation.getArgument(0);
            String sql = query.getSqlSegment();
            if (sql.contains("state NOT IN")) {
                assertTrue(sql.contains("finish_time >="));
                assertTrue(sql.contains("ORDER BY finish_time DESC"));
                long after = System.currentTimeMillis() - java.util.concurrent.TimeUnit.MINUTES.toMillis(30);
                assertTrue(query.getParamNameValuePairs().values().stream().anyMatch(value ->
                        value instanceof Long && (Long) value >= before && (Long) value <= after));
                return completed;
            }
            assertTrue(sql.contains("ORDER BY create_time ASC"));
            return java.util.Collections.singletonList(active);
        }).when(mapper).selectList(any());
        service = new DeploymentTaskServiceImpl(historyService, fileService, mapper, mock(com.windsoft.shipyard.service.DeploymentAdmissionService.class));
        java.util.List<DeploymentTaskStatus> result = service.recentTasks();
        assertEquals(7, result.size());
        assertEquals("running", result.get(0).getTaskId());
        assertTrue(result.get(6).isCompleted());
        verify(mapper, org.mockito.Mockito.times(2)).selectList(any());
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
