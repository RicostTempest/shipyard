package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.HostMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.hardware.GlobalMemory;
import oshi.hardware.NetworkIF;
import oshi.hardware.HWDiskStore;
import oshi.hardware.HWPartition;
import oshi.software.os.OSFileStore;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.PostConstruct;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 定时采集真实 CPU、物理内存、挂载点、网络和磁盘 IO，保存有界内存历史
 */
@Service
@EnableScheduling
@Slf4j
public class HostMonitorService {
    private static final int PERCENT_SCALE = 100;
    private static final int HISTORY_LIMIT = 180;
    private final SystemInfo systemInfo = new SystemInfo();
    private final Deque<HostMetrics> history = new ArrayDeque<>();
    private final Map<String, long[]> networkCounters = new HashMap<>(16);
    private final Map<String, long[]> diskCounters = new HashMap<>(16);
    private long[] cpuTicks;
    private long previousNanos;
    private volatile HostMetrics current;

    /** 初始化首个采样点；首次 CPU/IO 速率明确为不可用。 */
    @PostConstruct
    public void initialize() { sample(); }

    /** 固定延迟采集，避免请求触发阻塞采样或互相竞争。 */
    @Scheduled(fixedDelay = 3000, initialDelay = 3000)
    public synchronized void sample() {
        HostMetrics point = new HostMetrics();
        point.setTimestamp(System.currentTimeMillis());
        long now = System.nanoTime();
        double seconds = previousNanos == 0 ? 0 : (now - previousNanos) / 1_000_000_000.0;
        point.setScope(Files.exists(Paths.get("/.dockerenv")) ? "container-visible" : "operating-system");
        sampleBase(point);
        sampleFilesystems(point);
        sampleNetwork(point, seconds);
        sampleDisks(point, seconds);
        point.setSamplingDurationMillis((System.nanoTime() - now) / 1_000_000.0);
        previousNanos = now;
        current = point;
        synchronized (history) {
            history.addLast(point);
            while (history.size() > HISTORY_LIMIT) { history.removeFirst(); }
        }
    }

    private void sampleBase(HostMetrics point) {
        try {
            point.setHostname(systemInfo.getOperatingSystem().getNetworkParams().getHostName());
            point.setOperatingSystem(systemInfo.getOperatingSystem().toString());
            point.setArchitecture(System.getProperty("os.arch"));
            point.setUptime(systemInfo.getOperatingSystem().getSystemUptime());
            CentralProcessor cpu = systemInfo.getHardware().getProcessor();
            point.setCpuModel(cpu.getProcessorIdentifier().getName());
            point.setLogicalCores(cpu.getLogicalProcessorCount());
            point.setPhysicalCores(cpu.getPhysicalProcessorCount());
            if (cpuTicks != null) { point.setCpuPercent(Math.max(0, Math.min(PERCENT_SCALE, cpu.getSystemCpuLoadBetweenTicks(cpuTicks) * PERCENT_SCALE))); }
            cpuTicks = cpu.getSystemCpuLoadTicks();
            double[] load = cpu.getSystemLoadAverage(3);
            point.setLoad1(available(load[0])); point.setLoad5(available(load[1])); point.setLoad15(available(load[2]));
            GlobalMemory memory = systemInfo.getHardware().getMemory();
            point.setMemoryTotal(memory.getTotal());
            point.setMemoryUsed(Math.max(0, memory.getTotal() - memory.getAvailable()));
            point.setMemoryPercent(percent(point.getMemoryUsed(), point.getMemoryTotal()));
            point.setSwapTotal(memory.getVirtualMemory().getSwapTotal());
            point.setSwapUsed(memory.getVirtualMemory().getSwapUsed());
        } catch (RuntimeException | LinkageError ex) { point.getWarnings().add("部分主机基础信息不可用"); log.debug("Host base sampling failed", ex); }
    }

    private void sampleFilesystems(HostMetrics point) {
        try {
            for (OSFileStore store : systemInfo.getOperatingSystem().getFileSystem().getFileStores()) {
                if (store.getTotalSpace() <= 0) { continue; }
                HostMetrics.Disk disk = new HostMetrics.Disk();
                disk.setName(store.getName()); disk.setMount(store.getMount()); disk.setType(store.getType());
                disk.setVolume(store.getVolume()); disk.setOptions(store.getOptions());
                disk.setFree(store.getFreeSpace()); disk.setAvailable(store.getUsableSpace());
                if (store.getTotalInodes() > 0) {
                    disk.setTotalInodes(store.getTotalInodes()); disk.setFreeInodes(store.getFreeInodes());
                }
                disk.setTotal(store.getTotalSpace()); disk.setUsed(Math.max(0, store.getTotalSpace() - store.getUsableSpace()));
                disk.setPercent(percent(disk.getUsed(), disk.getTotal())); point.getDisks().add(disk);
            }
        } catch (RuntimeException | LinkageError ex) { point.getWarnings().add("挂载点信息不可用"); log.debug("Filesystem sampling failed", ex); }
    }

    private void sampleNetwork(HostMetrics point, double seconds) {
        try {
            double sentRate = 0; double receivedRate = 0; boolean warmed = false;
            Map<String,long[]> next = new HashMap<>(16);
            for (NetworkIF nic : systemInfo.getHardware().getNetworkIFs()) {
                HostMetrics.Network network = new HostMetrics.Network();
                network.setName(nic.getName()); network.setDisplayName(nic.getDisplayName());
                network.setAddresses(Arrays.asList(nic.getIPv4addr()));
                network.setSent(nic.getBytesSent()); network.setReceived(nic.getBytesRecv());
                long[] old = networkCounters.get(nic.getName());
                if (seconds > 0 && old != null) {
                    network.setSentPerSecond(rate(network.getSent(), old[0], seconds));
                    network.setReceivedPerSecond(rate(network.getReceived(), old[1], seconds));
                    sentRate += network.getSentPerSecond(); receivedRate += network.getReceivedPerSecond(); warmed = true;
                }
                next.put(nic.getName(), new long[]{network.getSent(),network.getReceived()});
                point.setNetworkSent(point.getNetworkSent()+network.getSent());
                point.setNetworkReceived(point.getNetworkReceived()+network.getReceived());
                point.getNetworks().add(network);
            }
            networkCounters.clear(); networkCounters.putAll(next);
            if (warmed) { point.setNetworkSentPerSecond(sentRate); point.setNetworkReceivedPerSecond(receivedRate); }
        } catch (RuntimeException | LinkageError ex) { point.getWarnings().add("网卡采样不可用"); log.debug("Network sampling failed", ex); }
    }

    private void sampleDisks(HostMetrics point, double seconds) {
        try {
            double read = 0; double write = 0; boolean warmed = false;
            Map<String,long[]> next = new HashMap<>(16);
            for (HWDiskStore disk : systemInfo.getHardware().getDiskStores()) {
                long[] old = diskCounters.get(disk.getName());
                if (seconds > 0 && old != null) { read += rate(disk.getReadBytes(),old[0],seconds); write += rate(disk.getWriteBytes(),old[1],seconds); warmed = true; }
                HostMetrics.PhysicalDisk device = new HostMetrics.PhysicalDisk();
                device.setName(disk.getName()); device.setModel(disk.getModel()); device.setSize(disk.getSize());
                device.setReadBytes(disk.getReadBytes()); device.setWriteBytes(disk.getWriteBytes());
                if (seconds > 0 && old != null) {
                    device.setReadPerSecond(rate(disk.getReadBytes(), old[0], seconds));
                    device.setWritePerSecond(rate(disk.getWriteBytes(), old[1], seconds));
                    device.setReadsPerSecond(rate(disk.getReads(), old[2], seconds));
                    device.setWritesPerSecond(rate(disk.getWrites(), old[3], seconds));
                }
                for (HWPartition part : disk.getPartitions()) {
                    HostMetrics.Partition partition = new HostMetrics.Partition();
                    partition.setName(part.getIdentification()); partition.setType(part.getType());
                    partition.setMount(part.getMountPoint()); partition.setSize(part.getSize());
                    device.getPartitions().add(partition);
                }
                point.getPhysicalDisks().add(device);
                next.put(disk.getName(), new long[]{disk.getReadBytes(), disk.getWriteBytes(), disk.getReads(), disk.getWrites()});
            }
            diskCounters.clear(); diskCounters.putAll(next);
            if (warmed) { point.setDiskReadPerSecond(read); point.setDiskWritePerSecond(write); }
        } catch (RuntimeException | LinkageError ex) { point.getWarnings().add("磁盘 IO 采样不可用"); log.debug("Disk IO sampling failed", ex); }
    }

    /** @return 最新真实主机采样 */
    public HostMetrics current() { return current; }
    /** @return 最多一百八十个、时间升序排列的采样点 */
    public List<HostMetrics> history() { synchronized (history) { return new ArrayList<>(history); } }
    private static Double available(double value) { return value < 0 || !Double.isFinite(value) ? null : value; }
    private static Double percent(long used,long total) { return total <= 0 ? null : Math.min(100,100.0*used/total); }
    private static double rate(long value,long old,double seconds) { return value < old ? 0 : (value-old)/seconds; }
}
