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
    private String runtimeId;
    private String state;
    private String startCommand;
    private String healthUrl;
    private String health;
    private String message;
    private boolean bound;
    private boolean canStart;
    private boolean canStop;
    private long checkedAt;
}
