package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Optional;
import java.util.List;
import com.windsoft.shipyard.dto.DeploymentLogEvent;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 异步部署任务创建、查询与实时订阅能力
 */
public interface DeploymentTaskService {

    /**
     * 排队使用最近一次成功部署的资源包启动服务。
     * @param configId 项目配置主键
     * @param restart 是否替换已运行的实例
     * @return 已持久化的启动任务
     */
    DeploymentTaskStatus startArtifactLaunch(Long configId, boolean restart);

    /**
     * 将指定资源包的启动请求加入部署队列。
     *
     * @param configId 服务配置主键
     * @param fileId 选中的上传资源主键
     * @return 已创建的启动任务
     */
    DeploymentTaskStatus startSelectedArtifact(Long configId, Long fileId);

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
     * 查询全部执行中任务及近三十分钟结束的任务，执行中按入队顺序返回。
     * @return 当前队列与最近历史
     */
    List<DeploymentTaskStatus> recentTasks();

    /**
     * 查询任务执行日志，已完成任务可从部署历史恢复日志。
     * @param taskId 任务标识
     * @return 已记录的任务日志
     * @throws IllegalArgumentException 任务不存在时抛出
     */
    List<DeploymentLogEvent> logs(String taskId);

    /**
     * 判断部署任务是否存在。
     *
     * @param taskId 部署任务ID
     * @return 任务存在时返回 true
     */
    boolean exists(String taskId);
}
