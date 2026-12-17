package com.windsoft.shipyard.dto;

import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 项目运行状态与可验证的运行实例标识
 */
@Data
public class ProjectRuntimeStatus {
    private String type;
    /** 当前解析到的实际 PID 或容器完整 ID，仅供展示和安全操作。 */
    private String runtimeId;
    /** 保存的稳定容器名称；系统进程仍使用经过身份校验的 PID。 */
    private String runtimeReference;
    private String state;
    private String startCommand;
    private String healthUrl;
    private String logPath;
    private String health;
    private String message;
    private boolean bound;
    private boolean canStart;
    private boolean canStop;
    private Long artifactFileId;
    private String artifactName;
    private boolean artifactAvailable;
    private boolean canRestart;
    private boolean canSelectArtifact;
    private DeploymentTaskStatus launchTask;
    private long checkedAt;
}
