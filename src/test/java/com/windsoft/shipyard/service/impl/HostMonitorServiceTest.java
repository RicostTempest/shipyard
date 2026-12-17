package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.service.HostMonitorService;
import com.windsoft.shipyard.dto.HostMetrics;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 原生主机采样的真实内存口径、首采空速率和历史顺序测试
 */
class HostMonitorServiceTest {
    private static final int OVERFLOW_SAMPLE_COUNT = 181;
    @Test void samplesPhysicalMemoryAndLeavesFirstRateUnavailable() {
        HostMonitorService service=new HostMonitorService();service.sample();HostMetrics first=service.current();
        assertNotNull(first);assertTrue(first.getTimestamp()>0);assertNull(first.getCpuPercent());assertNull(first.getDiskReadPerSecond());
        assertTrue(first.getMemoryTotal()>0);assertTrue(first.getMemoryUsed()>=0);assertTrue(first.getMemoryUsed()<=first.getMemoryTotal());
        service.sample();assertEquals(2,service.history().size());assertTrue(service.current().getTimestamp()>=first.getTimestamp());
        assertNotSame(service.history(),service.history());
    }
    @Test void historyIsBoundedAndRetainsNewestSamples() {
        HostMonitorService service = new HostMonitorService();
        @SuppressWarnings("unchecked")
        Deque<HostMetrics> history = (Deque<HostMetrics>) ReflectionTestUtils.getField(service, "history");
        for (int index = 0; index < OVERFLOW_SAMPLE_COUNT; index++) {
            HostMetrics metric = new HostMetrics(); metric.setTimestamp(index); history.addLast(metric);
        }
        service.sample();
        assertEquals(180, service.history().size());
        assertEquals(2, service.history().get(0).getTimestamp());
        assertSame(service.current(), service.history().get(179));
        assertTrue(service.current().getSamplingDurationMillis() >= 0);
    }
    @Test void cachedReadsDoNotWaitForSamplingMonitor() throws Exception {
        HostMonitorService service = new HostMonitorService();
        ExecutorService reader = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2), runnable -> new Thread(runnable, "host-monitor-read-test"), new ThreadPoolExecutor.AbortPolicy());
        try {
            synchronized (service) {
                assertNull(reader.submit(service::current).get(1, TimeUnit.SECONDS));
                assertTrue(reader.submit(service::history).get(1, TimeUnit.SECONDS).isEmpty());
            }
        } finally { reader.shutdownNow(); }
    }
}
