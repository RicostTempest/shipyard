package com.windsoft.shipyard.dto;

import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 进程快照与防 PID 重用身份摘要，不输出进程命令行秘密
 */
@Data
public class SystemProcess {
    private int pid;
    private int parentPid;
    private String name;
    private String applicationName;
    private String commandSummary;
    private String executablePath;
    private String workingDirectory;
    private String user;
    private String state;
    private double cpuPercent;
    private long memoryBytes;
    private int threads;
    private long startTime;
    private String identity;
    private boolean protectedProcess;
}
