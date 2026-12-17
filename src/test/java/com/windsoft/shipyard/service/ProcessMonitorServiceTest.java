package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.Event;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.EventType;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.ProcessThread;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.Status;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import oshi.software.os.OSProcess;
import oshi.software.os.OSThread;
import oshi.software.os.OperatingSystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 验证默认关闭、异常采样、退出留存和进程身份校验
 */
class ProcessMonitorServiceTest {
    private static final int PID = 123;
    private static final long CREATE_TIME = 100L;
    private static final String IDENTITY = PID + ":" + CREATE_TIME;

    @TempDir
    Path storage;
    private final AtomicLong now = new AtomicLong(1_790_000_000_000L);
    private final AtomicLong cpu = new AtomicLong();
    private final AtomicInteger threads = new AtomicInteger(20);
    private final OperatingSystem os = mock(OperatingSystem.class);
    private final OSProcess process = mock(OSProcess.class);
    private final Clock clock = mock(Clock.class);
    private ProcessMonitorService service;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(os.getProcess(PID)).thenReturn(process);
        when(process.getProcessID()).thenReturn(PID);
        when(process.getStartTime()).thenReturn(CREATE_TIME);
        when(process.getName()).thenReturn("external");
        when(process.getState()).thenReturn(OSProcess.State.RUNNING);
        when(process.getResidentSetSize()).thenReturn(1024L);
        when(process.getUserTime()).thenAnswer(call -> cpu.get());
        when(process.getThreadCount()).thenAnswer(call -> threads.get());
        service = newService();
    }

    @AfterEach
    void close() {
        service.close();
    }

    @Test
    void noProcessIsProbedUntilMonitoringIsEnabled() {
        service.restore();
        service.sample();
        verifyNoInteractions(os);
        assertEquals(Collections.emptyList(), service.list());
    }

    @Test
    void recordsRemainReadableAfterExitAndCenterRestart() {
        String id = service.start(PID, IDENTITY).getId();
        assertEquals(id, service.start(PID, IDENTITY).getId());
        assertNull(service.detail(id).getSamples().get(0).getCpuPercent());
        advance(3_500L);
        assertEquals(35.0, service.detail(id).getSamples().get(1).getCpuPercent());

        when(os.getProcess(PID)).thenReturn(null);
        advance(0L);
        assertEquals(Status.PROCESS_UNAVAILABLE, service.detail(id).getSummary().getStatus());
        assertEquals(now.get(), service.detail(id).getSummary().getEndedAt());

        ProcessMonitorService restored = newService();
        try {
            restored.restore();
            assertEquals(service.detail(id), restored.detail(id));
            assertEquals(id, restored.list().get(0).getId());
        } finally {
            restored.close();
        }
    }

    @Test
    void manualStopAndPidReuseKeepSessionsSeparate() {
        String id = service.start(PID, IDENTITY).getId();
        service.stop(id);
        advance(0L);
        assertEquals(Status.STOPPED, service.detail(id).getSummary().getStatus());
        assertEquals(1, service.detail(id).getSamples().size());

        String nextId = service.start(PID, IDENTITY).getId();
        assertNotEquals(id, nextId);
        when(process.getStartTime()).thenReturn(CREATE_TIME + 1);
        advance(0L);
        assertEquals(Status.PROCESS_UNAVAILABLE, service.detail(nextId).getSummary().getStatus());
        assertEquals(1, service.detail(nextId).getSamples().size());
        assertThrows(ResponseStatusException.class, () -> service.start(PID, IDENTITY));
    }

    @Test
    void exposesCurrentThreadNamesForAnActiveMonitor() {
        OSThread worker = mock(OSThread.class);
        when(worker.getOwningProcessId()).thenReturn(PID);
        when(worker.getThreadId()).thenReturn(321);
        when(worker.getName()).thenReturn("orders-worker-1");
        when(worker.getState()).thenReturn(OSProcess.State.RUNNING);
        OSThread unnamed = mock(OSThread.class);
        when(unnamed.getOwningProcessId()).thenReturn(PID);
        when(unnamed.getThreadId()).thenReturn(322);
        when(unnamed.getName()).thenReturn(null);
        when(unnamed.getState()).thenReturn(OSProcess.State.SLEEPING);
        when(process.getThreadDetails()).thenReturn(java.util.Arrays.asList(unnamed, worker));

        String id = service.start(PID, IDENTITY).getId();

        List<ProcessThread> threads = service.threads(id);
        assertEquals(2, threads.size());
        assertEquals("orders-worker-1", threads.get(1).getName());
        assertEquals(321, threads.get(1).getTid());
        assertEquals("SLEEPING", threads.get(0).getState());
    }

    @Test
    void recordsSustainedAnomaliesAndSamplesHotThreadsOnlyOnce() {
        OSThread hot = mock(OSThread.class);
        when(hot.getOwningProcessId()).thenReturn(PID);
        when(hot.getThreadId()).thenReturn(321);
        when(hot.getStartTime()).thenReturn(CREATE_TIME);
        when(hot.getState()).thenReturn(OSProcess.State.RUNNING);
        when(hot.getUserTime()).thenAnswer(call -> now.get() % 800_000_000_000L);
        when(process.getThreadDetails()).thenReturn(Collections.singletonList(hot));

        String id = service.start(PID, IDENTITY).getId();
        threads.set(42);
        advance(10_000L);
        for (int i = 0; i < 30; i++) {
            advance(9_500L);
        }
        List<Event> events = service.detail(id).getEvents();
        assertEquals(2, events.size());
        assertEquals(EventType.HIGH_CPU, events.get(0).getType());
        assertEquals(100.0, events.get(0).getPeak());
        assertEquals(321, events.get(0).getHotThreads().get(0).getTid());
        assertEquals(EventType.THREAD_GROWTH, events.get(1).getType());
        assertEquals(42.0, events.get(1).getPeak());
        verify(process, times(2)).getThreadDetails();

        threads.set(20);
        advance(100L);
        assertEquals(now.get(), service.detail(id).getEvents().get(0).getRecoveredAt());
        assertEquals(now.get(), service.detail(id).getEvents().get(1).getRecoveredAt());
    }

    private ProcessMonitorService newService() {
        return new ProcessMonitorService(new ObjectMapper(), storage, os, clock,
                () -> TimeUnit.MILLISECONDS.toNanos(now.get()));
    }

    private void advance(long cpuMillis) {
        now.addAndGet(10_000L);
        cpu.addAndGet(cpuMillis);
        service.sample();
    }
}
