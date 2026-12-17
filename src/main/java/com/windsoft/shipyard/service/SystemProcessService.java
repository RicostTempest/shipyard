package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.ProcessStopRequest;
import com.windsoft.shipyard.dto.SystemProcess;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import oshi.SystemInfo;
import oshi.software.os.OSProcess;
import oshi.software.os.OperatingSystem;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;
import java.util.Comparator;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 进程列表与受控停止，保护当前服务和所有祖先进程
 */
@Service
@RequiredArgsConstructor
public class SystemProcessService {
    private static final String PROCESS_IDENTITY_CHANGED = "进程身份已改变，已取消停止";
    private static final String STALE_PROCESS_IDENTITY = "进程已退出或 PID 被复用，请刷新列表";
    private static final String PROTECTED_PROCESS = "禁止停止系统初始进程、Shipyard 自身或其祖先进程";
    private static final String STOP_CONFIRMATION_REQUIRED = "请确认停止进程";
    private final RuntimeNativeAdapter adapter;
    private final SystemInfo info = new SystemInfo();

    /**
     * 搜索真实进程，最多返回五百项。
     * @param search 应用名称、安全启动摘要、目录、PID 或用户过滤
     * @param sort cpu、memory、pid 或 name
     * @return 已排序的进程快照
     */
    public List<SystemProcess> list(String search,String sort) {
        OperatingSystem os = info.getOperatingSystem(); Set<Integer> protectedIds = protectedIds(os);
        String query = search == null ? "" : search.toLowerCase(Locale.ROOT).trim();
        List<SystemProcess> result = new ArrayList<>();
        for (OSProcess process : os.getProcesses()) {
            if (!(process.getName()+" "+process.getProcessID()+" "+process.getUser()).toLowerCase(Locale.ROOT).contains(query)) { continue; }
            SystemProcess item = new SystemProcess(); item.setPid(process.getProcessID()); item.setParentPid(process.getParentProcessID());
            item.setName(process.getName()); item.setUser(process.getUser()); item.setState(process.getState().name());
            item.setCpuPercent(Math.max(0,process.getProcessCpuLoadCumulative()*100 / Runtime.getRuntime().availableProcessors()));
            item.setMemoryBytes(process.getResidentSetSize()); item.setThreads(process.getThreadCount());
            item.setStartTime(process.getStartTime()); item.setIdentity(identity(process));
            item.setProtectedProcess(protectedIds.contains(process.getProcessID()));
            ProcessDisplayDetails.enrich(item, process);
            if (ProcessDisplayDetails.matches(item, query)) { result.add(item); }
        }
        Comparator<SystemProcess> comparator = "pid".equals(sort) ? Comparator.comparingInt(SystemProcess::getPid)
                : "name".equals(sort) ? Comparator.comparing(SystemProcess::getApplicationName,String.CASE_INSENSITIVE_ORDER)
                : "cpu".equals(sort) ? Comparator.comparingDouble(SystemProcess::getCpuPercent).reversed()
                : Comparator.comparingLong(SystemProcess::getMemoryBytes).reversed();
        return result.stream().sorted(comparator.thenComparingInt(SystemProcess::getPid)).limit(500).collect(Collectors.toList());
    }

    /**
     * 重新校验进程身份后发送正常终止信号，不使用 kill -9。
     * @param request 已确认的 PID 和列表身份
     * @throws Exception 系统拒绝操作或身份已改变
     */
    public synchronized void stop(ProcessStopRequest request) throws Exception {
        if (!request.isConfirmed()) { throw new IllegalArgumentException(STOP_CONFIRMATION_REQUIRED); }
        OperatingSystem os = info.getOperatingSystem();
        if (protectedIds(os).contains(request.getPid())) { throw new IllegalArgumentException(PROTECTED_PROCESS); }
        OSProcess process = os.getProcess(request.getPid());
        if (process == null || !identity(process).equals(request.getIdentity())) { throw new ResponseStatusException(HttpStatus.CONFLICT,STALE_PROCESS_IDENTITY); }
        RuntimeNativeAdapter.Identity nativeIdentity = adapter.process(String.valueOf(request.getPid()));
        // Check OSHI identity again after obtaining native identity, closing the handoff race.
        OSProcess latest = os.getProcess(request.getPid());
        if (nativeIdentity == null || latest == null || !identity(latest).equals(request.getIdentity())) { throw new ResponseStatusException(HttpStatus.CONFLICT,PROCESS_IDENTITY_CHANGED); }
        adapter.stopProcess(String.valueOf(request.getPid()),nativeIdentity.getFingerprint());
    }
    static String identity(OSProcess process) { return process.getProcessID()+":"+process.getStartTime(); }
    private static Set<Integer> protectedIds(OperatingSystem os) {
        Set<Integer> ids = new HashSet<>(); ids.add(0); ids.add(1); ids.add(2); ids.add(3); ids.add(4); int pid = os.getProcessId();
        while (pid > 0 && ids.add(pid)) { OSProcess process = os.getProcess(pid); if (process == null) { break; } pid = process.getParentProcessID(); }
        return ids;
    }
}
