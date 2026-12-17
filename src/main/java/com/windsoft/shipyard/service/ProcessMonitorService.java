package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProcessMonitorRecord;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.Event;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.EventType;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.HotThread;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.ProcessThread;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.Sample;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.Status;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.Summary;
import com.windsoft.shipyard.dto.SystemProcess;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import oshi.SystemInfo;
import oshi.software.os.OSProcess;
import oshi.software.os.OSThread;
import oshi.software.os.OperatingSystem;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 按进程实例手动启停采样，并保存退出后的指标与异常记录
 */
@Service
@Slf4j
public class ProcessMonitorService {
    private static final long SAMPLE_INTERVAL_MILLIS = 10_000;
    private static final long MAX_SAMPLE_GAP_MILLIS = 3 * SAMPLE_INTERVAL_MILLIS;
    private static final int ACTIVE_LIMIT = 10;
    private static final int HISTORY_LIMIT = 100;
    private static final int SAMPLE_LIMIT = 360;
    private static final int EVENT_LIMIT = 50;
    private static final double HIGH_CPU_PERCENT = 90;
    private static final long HIGH_CPU_MILLIS = 60_000;
    private static final int MIN_THREAD_INCREASE = 16;
    private static final long THREAD_GROWTH_MILLIS = 300_000;
    private static final int HOT_THREAD_LIMIT = 5;

    private final ProcessMonitorStore store;
    private final OperatingSystem os;
    private final Clock clock;
    private final LongSupplier nanoTime;
    private final Map<String, ProcessMonitorRecord> records = new HashMap<>();
    private final Map<String, Observation> observations = new HashMap<>();
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "shipyard-process-monitor");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 使用中心数据目录初始化监控服务。
     * @param mapper 中心 JSON 序列化配置
     * @param databaseUrl 用于定位中心持久化目录的 SQLite 地址
     */
    @Autowired
    public ProcessMonitorService(ObjectMapper mapper, @Value("${spring.datasource.url}") String databaseUrl) {
        this(mapper, storagePath(databaseUrl),
                new SystemInfo().getOperatingSystem(), Clock.systemUTC(), System::nanoTime);
    }

    ProcessMonitorService(ObjectMapper mapper, Path storage, OperatingSystem os, Clock clock, LongSupplier nanoTime) {
        this.store = new ProcessMonitorStore(storage, mapper);
        this.os = os;
        this.clock = clock;
        this.nanoTime = nanoTime;
    }

    private static Path storagePath(String databaseUrl) {
        String databaseFile = databaseUrl.substring("jdbc:sqlite:".length());
        if (":memory:".equals(databaseFile) || databaseFile.trim().isEmpty()) {
            return null;
        }
        Path database = Paths.get(databaseFile).toAbsolutePath().normalize();
        return database.resolveSibling(database.getFileName() + ".process-monitors");
    }

    /** 恢复已有历史并启动独立采样调度。 */
    @PostConstruct
    public void initialize() {
        restore();
        sampler.scheduleWithFixedDelay(this::sample, SAMPLE_INTERVAL_MILLIS, SAMPLE_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** 停止本中心采样调度，保留可在中心重启后恢复的监控状态。 */
    @PreDestroy
    public void close() {
        sampler.shutdownNow();
    }

    /**
     * 查询正在监控和已经结束的记录摘要。
     * @return 按开启时间倒序排列的监控记录
     */
    public synchronized List<Summary> list() {
        return records.values().stream().map(ProcessMonitorRecord::getSummary)
                .sorted(Comparator.comparingLong(Summary::getStartedAt).reversed())
                .collect(Collectors.toList());
    }

    /**
     * 读取一次监控的详细记录，包括已退出的进程。
     * @param id 监控记录标识
     * @return 进程指标和异常事件
     * @throws ResponseStatusException 监控记录不存在
     */
    public synchronized ProcessMonitorRecord detail(String id) {
        ProcessMonitorRecord record = records.get(id);
        if (record == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "监控记录不存在或已超出保留范围");
        }
        return record;
    }

    /**
     * 读取活动监控进程的当前线程名称和状态。
     * @param id 监控记录标识
     * @return 按线程名称和 TID 排序的线程列表，已结束的监控返回空列表
     * @throws ResponseStatusException 监控记录不存在、进程已退出或身份已改变
     */
    public synchronized List<ProcessThread> threads(String id) {
        ProcessMonitorRecord record = detail(id);
        Summary summary = record.getSummary();
        if (summary.getStatus() != Status.ACTIVE) {
            return Collections.emptyList();
        }
        OSProcess process = os.getProcess(summary.getPid());
        if (!matches(process, summary.getIdentity())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "进程已退出、不可见或身份已改变，请刷新监控记录");
        }
        return threadDetails(process);
    }

    /**
     * 校验进程身份并为该实例开启监控，重复开启返回同一条活动记录。
     * @param pid 进程 ID
     * @param identity 进程列表返回的创建身份
     * @return 活动监控摘要
     * @throws ResponseStatusException 进程不可用、身份变化、达到监控数量上限或无法保存
     */
    public synchronized Summary start(int pid, String identity) {
        OSProcess process = os.getProcess(pid);
        if (!matches(process, identity)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "进程已退出、不可见或身份已改变，请刷新列表");
        }
        List<Summary> active = active();
        for (Summary summary : active) {
            if (summary.getIdentity().equals(identity)) {
                return summary;
            }
        }
        if (active.size() >= ACTIVE_LIMIT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "最多同时监控 " + ACTIVE_LIMIT + " 个进程");
        }

        SystemProcess display = new SystemProcess();
        display.setName(process.getName());
        ProcessDisplayDetails.enrich(display, process);
        long now = clock.millis();
        Summary summary = Summary.builder().id(UUID.randomUUID().toString()).status(Status.ACTIVE)
                .pid(pid).identity(identity).name(display.getApplicationName()).startedAt(now).build();
        Sample first = point(process, now, null);
        save(ProcessMonitorRecord.builder().summary(summary).samples(Collections.singletonList(first))
                .events(Collections.emptyList()).baselineThreads(first.getThreads()).build());
        observations.put(summary.getId(), new Observation(processCpuMillis(process), nanoTime.getAsLong(),
                null, null, null));
        return summary;
    }

    /**
     * 手动结束采样，保留已有历史。允许重复关闭。
     * @param id 监控记录标识
     * @return 结束后的监控摘要
     * @throws ResponseStatusException 监控记录不存在或无法保存
     */
    public synchronized Summary stop(String id) {
        ProcessMonitorRecord record = detail(id);
        if (record.getSummary().getStatus() == Status.ACTIVE) {
            return finish(record, Status.STOPPED);
        }
        return record.getSummary();
    }

    synchronized void restore() {
        try {
            records.putAll(store.load());
            trimHistory();
        } catch (IOException ex) {
            log.error("无法加载进程监控历史", ex);
        }
    }

    void sample() {
        List<Summary> targets;
        synchronized (this) {
            targets = active();
        }
        for (Summary target : targets) {
            try {
                OSProcess process = os.getProcess(target.getPid());
                recordSample(target.getId(), process);
            } catch (RuntimeException ex) {
                log.warn("进程监控采样失败，PID {}", target.getPid(), ex);
            }
        }
    }

    private synchronized void recordSample(String id, OSProcess process) {
        ProcessMonitorRecord previous = records.get(id);
        if (previous == null || previous.getSummary().getStatus() != Status.ACTIVE) {
            return;
        }
        Summary summary = previous.getSummary();
        if (!matches(process, summary.getIdentity())) {
            finish(previous, Status.PROCESS_UNAVAILABLE);
            return;
        }
        long now = clock.millis();
        long tick = nanoTime.getAsLong();
        Observation before = observations.get(id);
        long elapsedMillis = before == null ? 0 : TimeUnit.NANOSECONDS.toMillis(tick - before.getTick());
        boolean contiguous = elapsedMillis > 0 && elapsedMillis <= MAX_SAMPLE_GAP_MILLIS;
        long cpuMillis = processCpuMillis(process);
        Double cpu = contiguous ? cpuPercent(cpuMillis - before.getCpuMillis(), elapsedMillis) : null;
        Sample point = point(process, now, cpu);
        Integer baseline = previous.getBaselineThreads();
        if (baseline == null) {
            baseline = point.getThreads();
        }
        boolean highCpu = cpu != null && cpu >= HIGH_CPU_PERCENT;
        boolean threadGrowth = point.getThreads() != null && baseline != null
                && point.getThreads() - baseline >= Math.max(MIN_THREAD_INCREASE, baseline * 0.5);
        Long cpuSince = since(highCpu, contiguous ? before.getCpuSince() : null, tick);
        Long growthSince = since(threadGrowth, contiguous ? before.getGrowthSince() : null, tick);

        List<Event> events = new ArrayList<>(previous.getEvents());
        Event cpuEvent = openEvent(events, EventType.HIGH_CPU);
        Map<Integer, ThreadCounter> threads = null;
        List<HotThread> hotThreads = Collections.emptyList();
        if (highCpu && cpuEvent == null
                && sustained(cpuSince, tick, HIGH_CPU_MILLIS - SAMPLE_INTERVAL_MILLIS)) {
            threads = threadCounters(process);
            if (contiguous && before.getThreads() != null) {
                hotThreads = hotspots(before.getThreads(), threads, elapsedMillis);
                threads = null;
            }
        }
        updateEvent(events, previous.getSamples(), EventType.HIGH_CPU, cpu, cpuSince, tick,
                HIGH_CPU_MILLIS, now, hotThreads);
        updateEvent(events, previous.getSamples(), EventType.THREAD_GROWTH, point.getThreads(), growthSince, tick,
                THREAD_GROWTH_MILLIS, now, Collections.emptyList());
        trimEvents(events);

        List<Sample> samples = previous.getSamples();
        int retainedFrom = Math.max(0, samples.size() - SAMPLE_LIMIT + 1);
        List<Sample> updated = new ArrayList<>(samples.subList(retainedFrom, samples.size()));
        updated.add(point);
        save(previous.toBuilder().samples(Collections.unmodifiableList(updated))
                .events(Collections.unmodifiableList(events)).baselineThreads(baseline).build());
        observations.put(id, new Observation(cpuMillis, tick, cpuSince, growthSince, threads));
    }

    private static List<HotThread> hotspots(Map<Integer, ThreadCounter> previous,
            Map<Integer, ThreadCounter> current, long elapsedMillis) {
        List<HotThread> threads = new ArrayList<>();
        current.forEach((id, counter) -> {
            ThreadCounter before = previous.get(id);
            if (before == null || before.getStartedAt() != counter.getStartedAt()) {
                return;
            }
            Double percent = cpuPercent(counter.getCpuMillis() - before.getCpuMillis(), elapsedMillis);
            if (percent != null && percent > 0) {
                threads.add(HotThread.builder().tid(id).name(counter.getName())
                        .state(counter.getState()).cpuPercent(percent).build());
            }
        });
        return threads.stream().sorted(Comparator.comparingDouble(HotThread::getCpuPercent).reversed()
                        .thenComparingInt(HotThread::getTid))
                .limit(HOT_THREAD_LIMIT).collect(Collectors.toList());
    }

    private static Map<Integer, ThreadCounter> threadCounters(OSProcess process) {
        Map<Integer, ThreadCounter> threads = new HashMap<>();
        try {
            for (OSThread thread : process.getThreadDetails()) {
                if (thread.getOwningProcessId() == process.getProcessID() && thread.getStartTime() > 0) {
                    threads.put(thread.getThreadId(), new ThreadCounter(thread.getStartTime(),
                            thread.getKernelTime() + thread.getUserTime(), thread.getName(), thread.getState().name()));
                }
            }
        } catch (RuntimeException ex) {
            log.debug("无法采集 PID {} 的线程明细", process.getProcessID(), ex);
        }
        return threads;
    }

    private static List<ProcessThread> threadDetails(OSProcess process) {
        try {
            return process.getThreadDetails().stream()
                    .filter(thread -> thread.getOwningProcessId() == process.getProcessID())
                    .map(thread -> ProcessThread.builder().tid(thread.getThreadId()).name(thread.getName())
                            .state(thread.getState() == null ? null : thread.getState().name()).build())
                    .sorted(Comparator.comparing(ProcessThread::getName,
                                    Comparator.nullsFirst(String.CASE_INSENSITIVE_ORDER))
                            .thenComparingInt(ProcessThread::getTid))
                    .collect(Collectors.toList());
        } catch (RuntimeException ex) {
            log.debug("无法采集 PID {} 的线程明细", process.getProcessID(), ex);
            return Collections.emptyList();
        }
    }

    private static Event openEvent(List<Event> events, EventType type) {
        return events.stream().filter(event -> event.getType() == type && event.getRecoveredAt() == null)
                .findFirst().orElse(null);
    }

    private static void updateEvent(List<Event> events, List<Sample> samples, EventType type, Number value, Long since,
            long tick, long duration, long now, List<HotThread> hotThreads) {
        Event open = openEvent(events, type);
        if (open == null && sustained(since, tick, duration)) {
            long startedAt = now - TimeUnit.NANOSECONDS.toMillis(tick - since);
            double peak = value.doubleValue();
            for (Sample sample : samples) {
                if (sample.getTimestamp() >= startedAt) {
                    Number observed = type == EventType.HIGH_CPU ? (Number) sample.getCpuPercent() : sample.getThreads();
                    if (observed != null) {
                        peak = Math.max(peak, observed.doubleValue());
                    }
                }
            }
            events.add(Event.builder().type(type).startedAt(startedAt).peak(peak)
                    .hotThreads(hotThreads).build());
        } else if (open != null && value != null) {
            Event.EventBuilder updated = open.toBuilder();
            if (since == null) {
                updated.recoveredAt(now);
            } else {
                updated.peak(Math.max(open.getPeak(), value.doubleValue()));
                if (!hotThreads.isEmpty()) {
                    updated.hotThreads(hotThreads);
                }
            }
            events.set(events.indexOf(open), updated.build());
        }
    }

    private static void trimEvents(List<Event> events) {
        if (events.size() > EVENT_LIMIT) {
            events.stream().filter(event -> event.getRecoveredAt() != null).findFirst().ifPresent(events::remove);
        }
    }

    private Summary finish(ProcessMonitorRecord record, Status status) {
        Summary summary = record.getSummary().toBuilder().status(status).endedAt(clock.millis()).build();
        save(record.toBuilder().summary(summary).build());
        observations.remove(summary.getId());
        trimHistory();
        return summary;
    }

    private List<Summary> active() {
        return records.values().stream().map(ProcessMonitorRecord::getSummary)
                .filter(summary -> summary.getStatus() == Status.ACTIVE).collect(Collectors.toList());
    }

    private void trimHistory() {
        List<Summary> expired = records.values().stream().map(ProcessMonitorRecord::getSummary)
                .filter(summary -> summary.getStatus() != Status.ACTIVE)
                .sorted(Comparator.comparing(Summary::getEndedAt).reversed()).skip(HISTORY_LIMIT)
                .collect(Collectors.toList());
        for (Summary summary : expired) {
            try {
                store.delete(summary.getId());
                records.remove(summary.getId());
            } catch (IOException ex) {
                log.warn("无法清理旧进程监控记录 {}", summary.getId(), ex);
            }
        }
    }

    private void save(ProcessMonitorRecord record) {
        try {
            store.save(record);
            records.put(record.getSummary().getId(), record);
        } catch (IOException ex) {
            log.warn("无法保存进程监控记录 {}", record.getSummary().getId(), ex);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法保存进程监控记录", ex);
        }
    }

    private static boolean matches(OSProcess process, String identity) {
        return process != null && process.getStartTime() > 0 && process.getState() != OSProcess.State.INVALID
                && process.getState() != OSProcess.State.ZOMBIE && identity.equals(SystemProcessService.identity(process));
    }

    private static Sample point(OSProcess process, long now, Double cpu) {
        int threads = process.getThreadCount();
        return Sample.builder().timestamp(now).cpuPercent(cpu).memoryBytes(process.getResidentSetSize())
                .threads(threads > 0 ? threads : null).build();
    }

    private static long processCpuMillis(OSProcess process) {
        return process.getKernelTime() + process.getUserTime();
    }

    private static Double cpuPercent(long cpuMillis, long elapsedMillis) {
        return cpuMillis < 0 ? null : Math.round(cpuMillis * 10_000.0 / elapsedMillis) / 100.0;
    }

    private static Long since(boolean exceeded, Long previous, long tick) {
        return exceeded ? (previous == null ? Long.valueOf(tick) : previous) : null;
    }

    private static boolean sustained(Long since, long tick, long duration) {
        return since != null && TimeUnit.NANOSECONDS.toMillis(tick - since) >= duration;
    }

    @lombok.Value
    private static class Observation {
        long cpuMillis;
        long tick;
        Long cpuSince;
        Long growthSince;
        Map<Integer, ThreadCounter> threads;
    }

    @lombok.Value
    private static class ThreadCounter {
        long startedAt;
        long cpuMillis;
        String name;
        String state;
    }
}
