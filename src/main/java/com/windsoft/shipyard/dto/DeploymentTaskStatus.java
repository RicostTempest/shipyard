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
    /** 发布时间，Unix 毫秒时间戳。 */
    private Long createdAt;
    /** 任务结束时间，Unix 毫秒时间戳；未结束时为空。 */
    private Long finishedAt;

    /**
     * 创建兼容旧调用方的部署任务状态；时间由调用方或持久化记录补充。
     * @param taskId 异步部署任务标识
     * @param fileId 待部署文件标识
     * @param configId 部署项目标识
     * @param fileName 待部署文件名称
     * @param state 任务状态，例如 PENDING、RUNNING、SUCCESS、FAILED 或 INTERRUPTED
     * @param progress 部署进度百分比
     * @param message 当前部署阶段说明
     * @param completed 是否已经结束
     * @param deploymentId 关联发布记录标识，可为空
     * @param error 失败原因，可为空
     */
    public DeploymentTaskStatus(String taskId, Long fileId, Long configId, String fileName,
                                String state, int progress, String message, boolean completed,
                                Long deploymentId, String error) {
        this(taskId, fileId, configId, fileName, state, progress, message, completed,
                deploymentId, error, null, null);
    }
}
