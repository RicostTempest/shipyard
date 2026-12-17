package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.windsoft.shipyard.entity.DeploymentTask;
import com.windsoft.shipyard.mapper.DeploymentTaskMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 统一串行发布与平台更新的互斥准入，覆盖排队、同步和重启等待窗口
 */
@lombok.extern.slf4j.Slf4j
@Service
public class DeploymentAdmissionService {
    private final DeployConfigService configs;
    private final DeploymentTaskMapper tasks;
    private final Map<String, Long> reservations = new LinkedHashMap<>();
    private final Map<Long, String> runningProjects = new LinkedHashMap<>();
    private final ThreadLocal<String> execution = new ThreadLocal<>();
    private String platformTask;
    private boolean restartPending;
    private Thread workspaceMigrationOwner;

    /** 创建全局发布准入控制器。 @param configs 项目配置服务 @param tasks 持久化任务查询 */
    public DeploymentAdmissionService(DeployConfigService configs, DeploymentTaskMapper tasks) {
        this.configs = configs;
        this.tasks = tasks;
    }

    /** 原子预留发布名额，平台更新只允许在完全空闲时进入。
     * @param taskId 任务或同步调用标识 @param configId 发布配置主键
     * @throws ResponseStatusException 平台更新与其他发布发生冲突
     */
    public synchronized void reserve(String taskId, Long configId) {
        boolean platform = configs.getConfigById(configId)
                .map(config -> PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())).orElse(false);
        if (platformTask != null && !(workspaceMigrationOwner == Thread.currentThread() && !platform)) throw conflict("平台正在更新或迁移，暂不接受新的发布任务");
        if (platform) requireUpdateAllowed();
        reservations.put(taskId, configId);
        if (platform) platformTask = taskId;
    }

    /** 将排队任务绑定到执行线程并独占当前项目，避免与同步发布同时操作同一资源目录。
     * @param taskId 已预留的任务标识
     * @throws IllegalStateException 任务未预留时抛出
     * @throws ResponseStatusException 同一项目已有执行中的操作时抛出
     */
    public synchronized void beginExecution(String taskId) {
        if (!reservations.containsKey(taskId)) throw new IllegalStateException("发布准入凭证不存在");
        occupyProject(reservations.get(taskId), taskId);
        execution.set(taskId);
    }

    /** 为直接同步发布获取准入凭证，异步工作线程复用现有凭证。
     * @param configId 发布配置主键 @return 同步调用需释放的凭证，复用异步凭证时为 null
     * @throws ResponseStatusException 平台更新或同一项目的运行操作发生冲突时抛出
     */
    public synchronized String acquireExecution(Long configId) {
        if (execution.get() != null && execution.get().equals(runningProjects.get(configId))) return null;
        String ticket = UUID.randomUUID().toString();
        reserve(ticket, configId);
        try {
            occupyProject(configId, ticket);
        } catch (ResponseStatusException ex) {
            release(ticket);
            throw ex;
        }
        return ticket;
    }

    private void occupyProject(Long configId, String taskId) {
        if (runningProjects.putIfAbsent(configId, taskId) != null) {
            throw conflict("此服务正在发布或启动，请等待当前操作结束");
        }
    }

    /** 释放任务名额；平台已安排重启时继续保持互斥。
     * @param taskId 完成或提交失败的任务标识，允许 null
     */
    public synchronized void release(String taskId) {
        if (taskId == null) return;
        Long configId = reservations.remove(taskId);
        runningProjects.remove(configId, taskId);
        if (taskId.equals(execution.get())) execution.remove();
        if (taskId.equals(platformTask) && !restartPending) platformTask = null;
    }

    /** 标记已安排平台重启，阻止在旧进程退出前接收新任务。 */
    public synchronized void restartScheduled() { restartPending = true; }

    /**
     * 重启命令失败时持久化平台任务失败状态，再释放更新互斥。
     * 数据库写入失败不会阻止互斥释放，详细原因仍记录在服务日志。
     */
    public synchronized void restartFailed() {
        try {
            DeploymentTask task = platformTask == null || "directory-migration".equals(platformTask)
                    ? null : tasks.selectById(platformTask);
            if (task != null) {
                task.setState("FAILED");
                task.setMessage("平台启动命令执行失败，请查看启动输出");
                task.setError(task.getMessage());
                task.setFinishTime(java.time.LocalDateTime.now());
                tasks.updateById(task);
            }
        } catch (RuntimeException ex) {
            log.error("Unable to persist platform restart failure", ex);
        } finally {
            restartPending = false;
            platformTask = null;
        }
    }

    /**
     * 保留平台目录迁移窗口，期间禁止并行发布或自更新。
     * @throws ResponseStatusException 有进行中的发布或平台操作
     */
    public synchronized void reserveDirectoryMigration() {
        requireUpdateAllowed();
        platformTask = "directory-migration";
        restartPending = true;
    }

    /** 检查更新前置条件，服务器端始终重新检查。
     * @throws ResponseStatusException 当前存在排队、执行中或更新中的任务
     */
    public synchronized void requireUpdateAllowed() {
        if (platformTask != null || !reservations.isEmpty() || persistedActive() > 0)
            throw conflict("存在排队、执行中或等待重启的发布任务，请待全部结束后更新平台");
    }

    /** 查询更新上传区的可用状态。 @return 活跃数量、是否可更新及不可用说明 */
    public synchronized Map<String, Object> availability() {
        int count = Math.max(reservations.size(), persistedActive());
        boolean allowed = count == 0 && platformTask == null;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("activeCount", count);
        result.put("updateAllowed", allowed);
        result.put("restarting", restartPending);
        result.put("message", allowed ? "当前没有进行中的发布任务，可以上传平台更新包" : "发布任务尚未结束或平台正在重启，暂不可更新");
        return result;
    }

    /** 为当前执行线程保留发布工作目录迁移窗口。 */
    public synchronized void reserveWorkspaceMigration() {
        reserveWorkspaceMigration(Thread.currentThread());
    }

    synchronized void reserveWorkspaceMigration(Thread owner) {
        requireUpdateAllowed();
        workspaceMigrationOwner = owner;
        platformTask = "workspace-migration";
    }

    synchronized void cancelWorkspaceMigration(Thread owner) {
        if (workspaceMigrationOwner == owner && !owner.isAlive()) {
            workspaceMigrationOwner = null;
            platformTask = null;
        }
    }

    /** 释放当前迁移线程持有的准入窗口。 */
    public synchronized void releaseWorkspaceMigration() {
        if (workspaceMigrationOwner == Thread.currentThread()) {
            workspaceMigrationOwner = null;
            platformTask = null;
        }
    }

    /** @return 是否正在迁移发布工作目录 */
    public synchronized boolean workspaceMigrationActive() {
        return workspaceMigrationOwner != null;
    }

    /** @return 当前调用是否属于工作目录迁移线程 */
    public synchronized boolean isWorkspaceMigrationOwner() {
        return workspaceMigrationOwner == Thread.currentThread();
    }

    private int persistedActive() {
        Number count = tasks.selectCount(new LambdaQueryWrapper<DeploymentTask>().in(DeploymentTask::getState, "PENDING", "RUNNING"));
        return count == null ? 0 : count.intValue();
    }
    private ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
