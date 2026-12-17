package com.windsoft.shipyard.dto;

import java.util.List;
import java.util.ArrayList;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 真实主机采样，使用操作系统内存而非 JVM 堆；不可用数值为 null
 */
@Data
public class HostMetrics {
    private long timestamp;
    private String hostname;
    private String operatingSystem;
    private String architecture;
    private String cpuModel;
    private int logicalCores;
    private int physicalCores;
    private long uptime;
    private Double cpuPercent;
    private Double load1;
    private Double load5;
    private Double load15;
    private long memoryTotal;
    private long memoryUsed;
    private Double memoryPercent;
    private long swapTotal;
    private long swapUsed;
    private Double networkSentPerSecond;
    private Double networkReceivedPerSecond;
    private long networkSent;
    private long networkReceived;
    private Double diskReadPerSecond;
    private Double diskWritePerSecond;
    private String scope;
    private double samplingDurationMillis;
    private List<PhysicalDisk> physicalDisks = new ArrayList<>();
    private List<Disk> disks = new ArrayList<>();
    private List<Network> networks = new ArrayList<>();
    private List<String> warnings = new ArrayList<>();

    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 挂载点容量与空间
     */
    @Data
    public static class Disk {
        private String name;
        private String mount;
        private String type;
        private String volume;
        private String options;
        private long free;
        private long available;
        private Long totalInodes;
        private Long freeInodes;
        private long total;
        private long used;
        private Double percent;
    }

    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 只读物理磁盘与分区信息，不包含设备序列号
     */
    @Data
    public static class PhysicalDisk {
        private String name;
        private String model;
        private long size;
        private long readBytes;
        private long writeBytes;
        private Double readPerSecond;
        private Double writePerSecond;
        private Double readsPerSecond;
        private Double writesPerSecond;
        private List<Partition> partitions = new ArrayList<>();
    }

    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 操作系统报告的分区与挂载位置
     */
    @Data
    public static class Partition {
        private String name;
        private String type;
        private String mount;
        private long size;
    }

    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 单个非回环网络接口的计数器与采样速率
     */
    @Data
    public static class Network {
        private String name;
        private String displayName;
        private List<String> addresses;
        private long sent;
        private long received;
        private Double sentPerSecond;
        private Double receivedPerSecond;
    }
}
