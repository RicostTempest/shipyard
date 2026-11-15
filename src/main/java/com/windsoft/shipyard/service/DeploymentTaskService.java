package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Optional;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 异步部署任务创建、查询与实时订阅能力
 */
public interface DeploymentTaskService {

    /**
     * 创建并异步执行部署任务。
     *
     * @param fileId 上传文件ID
     * @param configId 部署配置ID
     * @return 已持久化的任务初始状态
     */
    DeploymentTaskStatus startDeployment(Long fileId, Long configId);

    /**
     * 创建携带客户端启动参数的异步发布任务。
     *
     * @param fileId 上传文件ID
     * @param configId 部署配置ID
     * @param deploymentArgs 本次发布的 sh 参数片段，允许为空
     * @return 已持久化的任务初始状态
     */
    DeploymentTaskStatus startDeployment(Long fileId, Long configId, String deploymentArgs);

    /**
     * 订阅部署任务进度和实时日志。
     *
     * @param taskId 部署任务ID
     * @return SSE 事件推送器
     */
    SseEmitter subscribe(String taskId);

    /**
     * 查询部署任务当前或最终状态。
     *
     * @param taskId 部署任务ID
     * @return 存在时返回任务状态
     */
    Optional<DeploymentTaskStatus> getTask(String taskId);

    /**
     * 判断部署任务是否存在。
     *
     * @param taskId 部署任务ID
     * @return 任务存在时返回 true
     */
    boolean exists(String taskId);
}
