package com.windsoft.shipyard.service;

import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.mapper.DeploymentTaskMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.util.Optional;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 发布队列与平台更新的原子互斥、失败恢复及同步入口验证
 */
class DeploymentAdmissionServiceTest {
    private DeployConfigService configs;
    private DeploymentTaskMapper tasks;
    private DeploymentAdmissionService service;

    @BeforeEach
    void setUp() {
        configs = mock(DeployConfigService.class);
        tasks = mock(DeploymentTaskMapper.class);
        DeployConfig normal = new DeployConfig(); normal.setCode("business");
        DeployConfig platform = new DeployConfig(); platform.setCode(PlatformUpdateSettingsService.CONFIG_CODE);
        when(configs.getConfigById(1L)).thenReturn(Optional.of(normal));
        when(configs.getConfigById(2L)).thenReturn(Optional.of(platform));
        service = new DeploymentAdmissionService(configs, tasks);
    }

    @Test
    void queuedOrRunningBusinessTaskBlocksPlatform() {
        service.reserve("queued", 1L);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.reserve("update", 2L)).getRawStatusCode());
        service.beginExecution("queued");
        assertThrows(ResponseStatusException.class, service::requireUpdateAllowed);
        service.release("queued");
        assertDoesNotThrow(() -> service.reserve("update", 2L));
    }

    @Test
    void multipleBusinessTasksCanQueueButPlatformIsExclusive() {
        service.reserve("one", 1L); service.reserve("two", 1L);
        assertEquals(2, service.availability().get("activeCount"));
        service.release("one"); service.release("two");
        service.reserve("platform", 2L);
        assertThrows(ResponseStatusException.class, () -> service.reserve("new", 1L));
        assertThrows(ResponseStatusException.class, () -> service.reserve("another", 2L));
    }

    @Test
    void failedPlatformTaskCanBeRetried() {
        service.reserve("platform", 2L); service.release("platform");
        assertEquals(true, service.availability().get("updateAllowed"));
        assertDoesNotThrow(() -> service.reserve("retry", 2L));
    }

    @Test
    void scheduledRestartRemainsLockedAfterTaskFinishes() {
        service.reserve("platform", 2L); service.restartScheduled(); service.release("platform");
        assertEquals(true, service.availability().get("restarting"));
        assertEquals(false, service.availability().get("updateAllowed"));
        assertThrows(ResponseStatusException.class, () -> service.acquireExecution(1L));
        service.restartFailed();
        assertDoesNotThrow(service::requireUpdateAllowed);
    }

    @Test
    void workerReusesTicketAndThreadLocalIsRemovedOnRelease() {
        service.reserve("worker", 1L); service.beginExecution("worker");
        assertNull(service.acquireExecution(1L));
        assertEquals(1, service.availability().get("activeCount"));
        service.release("worker");
        String synchronous = service.acquireExecution(1L);
        assertNotNull(synchronous); service.release(synchronous);
        assertEquals(0, service.availability().get("activeCount"));
    }

    @Test
    void synchronousPublishAndQueuedLaunchCannotExecuteForTheSameProject() {
        String synchronous = service.acquireExecution(1L);
        service.reserve("launch", 1L);
        assertThrows(ResponseStatusException.class, () -> service.beginExecution("launch"));
        assertThrows(ResponseStatusException.class, () -> service.acquireExecution(1L));
        service.release(synchronous);

        service.beginExecution("launch");
        assertNull(service.acquireExecution(1L));
        service.release("launch");
        assertEquals(0, service.availability().get("activeCount"));
    }

    @Test
    void persistedActiveTasksBlockUpdateAfterMemoryIsEmpty() {
        when(tasks.selectCount(any())).thenReturn(2L);
        assertThrows(ResponseStatusException.class, service::requireUpdateAllowed);
        assertEquals(2, service.availability().get("activeCount"));
        assertEquals(false, service.availability().get("updateAllowed"));
    }

    @Test
    void simultaneousPlatformSubmissionsAdmitExactlyOne() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        Callable<Boolean> candidate = () -> {
            ready.countDown(); start.await();
            try { service.reserve(Thread.currentThread().getName(), 2L); return true; }
            catch (ResponseStatusException expected) { return false; }
        };
        try {
            Future<Boolean> first = workers.submit(candidate), second = workers.submit(candidate);
            assertTrue(ready.await(2, TimeUnit.SECONDS)); start.countDown();
            assertNotEquals(first.get(2, TimeUnit.SECONDS), second.get(2, TimeUnit.SECONDS));
        } finally { workers.shutdownNow(); }
    }
    @Test
    void restartFailureIsPersistedAndReleasesTheUpdateLock() {
        com.windsoft.shipyard.entity.DeploymentTask task = new com.windsoft.shipyard.entity.DeploymentTask();
        task.setTaskId("update-failed"); task.setConfigId(2L); task.setState("SUCCESS");
        when(tasks.selectById("update-failed")).thenReturn(task);
        service.reserve("update-failed", 2L);
        service.restartScheduled();
        service.release("update-failed");
        service.restartFailed();
        assertEquals("FAILED", task.getState());
        assertNotNull(task.getFinishTime());
        assertTrue(task.getError().contains("启动命令执行失败"));
        verify(tasks).updateById(task);
        assertEquals(true, service.availability().get("updateAllowed"));
    }
}
