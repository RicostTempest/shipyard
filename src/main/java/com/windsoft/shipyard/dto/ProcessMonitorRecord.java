package com.windsoft.shipyard.dto;

import java.util.List;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Positive;
import javax.validation.constraints.Size;
import lombok.Builder;
import lombok.Data;
import lombok.Value;
import lombok.extern.jackson.Jacksonized;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 保存一次进程监控的生命周期、指标和异常证据
 */
@Value
@Builder(toBuilder = true)
@Jacksonized
public class ProcessMonitorRecord {
    Summary summary;
    List<Sample> samples;
    List<Event> events;
    Integer baselineThreads;

    @Data
    public static class StartRequest {
        @Positive
        private int pid;
        @NotBlank
        @Size(max = 64)
        private String identity;
    }

    public enum Status { ACTIVE, STOPPED, PROCESS_UNAVAILABLE }

    public enum EventType { HIGH_CPU, THREAD_GROWTH }

    @Value
    @Builder(toBuilder = true)
    @Jacksonized
    public static class Summary {
        String id;
        int pid;
        String identity;
        String name;
        long startedAt;
        Long endedAt;
        Status status;
    }

    @Value
    @Builder
    @Jacksonized
    public static class Sample {
        long timestamp;
        Double cpuPercent;
        long memoryBytes;
        Integer threads;
    }

    @Value
    @Builder(toBuilder = true)
    @Jacksonized
    public static class Event {
        EventType type;
        long startedAt;
        Long recoveredAt;
        double peak;
        List<HotThread> hotThreads;
    }

    @Value
    @Builder
    @Jacksonized
    public static class HotThread {
        int tid;
        String name;
        String state;
        double cpuPercent;
    }

    /**
     * 进程当前线程的可观测信息。
     */
    @Value
    @Builder
    @Jacksonized
    public static class ProcessThread {
        int tid;
        String name;
        String state;
    }
}
