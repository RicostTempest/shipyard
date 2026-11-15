package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 异步部署任务的进度与完成状态
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DeploymentTaskStatus {
    private String taskId;
    private Long fileId;
    private Long configId;
    private String fileName;
    private String state;
    private int progress;
    private String message;
    private boolean completed;
    private Long deploymentId;
    private String error;
}
