package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.dto.DeploymentLogEvent;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.DeploymentTask;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeploymentTaskMapper;
import com.windsoft.shipyard.service.DeploymentTaskService;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.UploadedFileService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 持久化异步部署任务执行与实时日志分发实现
 */
@Slf4j
@Service
public class DeploymentTaskServiceImpl implements DeploymentTaskService {

    private static final long SSE_TIMEOUT_MILLIS = 30L * 60L * 1000L;
    private static final long HEARTBEAT_SECONDS = 15L;
    private static final long TASK_RETENTION_MINUTES = 10L;
    private static final long PERSISTED_TASK_RETENTION_DAYS = 7L;
    private static final long IDLE_WORKER_TIMEOUT_SECONDS = 60L;

    private final DeployHistoryService deployHistoryService;
    private final UploadedFileService uploadedFileService;
    private final DeploymentTaskMapper deploymentTaskMapper;
    private final ExecutorService taskExecutor = new ThreadPoolExecutor(
            0, Integer.MAX_VALUE, IDLE_WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS,
            new SynchronousQueue<>(), new CustomizableThreadFactory("shipyard-deployment-"),
            new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(
            2, new CustomizableThreadFactory("shipyard-task-scheduler-"));
    private final Map<String, DeploymentTaskStatus> tasks = new ConcurrentHashMap<>();
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final Map<String, List<DeploymentLogEvent>> taskLogs = new ConcurrentHashMap<>();
    private final Map<SseEmitter, ScheduledFuture<?>> heartbeats = new ConcurrentHashMap<>();

    /**
     * 创建支持持久化查询的异步部署任务服务。
     *
     * @param deployHistoryService 部署执行与历史服务
     * @param uploadedFileService 上传文件服务
     * @param deploymentTaskMapper 部署任务数据访问接口
     */
    public DeploymentTaskServiceImpl(DeployHistoryService deployHistoryService,
                                     UploadedFileService uploadedFileService,
                                     DeploymentTaskMapper deploymentTaskMapper) {
        this.deployHistoryService = deployHistoryService;
        this.uploadedFileService = uploadedFileService;
        this.deploymentTaskMapper = deploymentTaskMapper;
        scheduler.scheduleAtFixedRate(
                this::cleanupPersistedTasks,
                PERSISTED_TASK_RETENTION_DAYS,
                1L,
                TimeUnit.DAYS
        );
    }

    /**
     * 创建持久化部署任务并提交到异步执行器。
     *
     * @param fileId 上传文件ID
     * @param configId 部署配置ID
     * @return 已创建的任务初始状态
     */
    @Override
    public DeploymentTaskStatus startDeployment(Long fileId, Long configId) {
        return startDeployment(fileId, configId, "");
    }

    /**
     * 创建部署任务，将客户端参数捕获在本次异步执行上下文中。
     *
     * @param fileId 上传文件ID
     * @param configId 部署配置ID
     * @param deploymentArgs 本次发布的 sh 参数片段，允许为空
     * @return 已创建的任务初始状态
     */
    @Override
    public DeploymentTaskStatus startDeployment(Long fileId, Long configId, String deploymentArgs) {
        UploadedFile file = uploadedFileService.getFileById(fileId)
                .orElseThrow(() -> new IllegalArgumentException("未找到待发布文件，请刷新页面后重试"));

        String taskId = UUID.randomUUID().toString();
        DeploymentTaskStatus status = new DeploymentTaskStatus(
                taskId,
                fileId,
                configId,
                file.getName(),
                "PENDING",
                0,
                "发布任务已创建",
                false,
                null,
                null
        );
        if (deploymentTaskMapper.insert(toEntity(status)) != 1) {
            throw new IllegalStateException("部署任务创建失败");
        }
        tasks.put(taskId, status);

        try {
            taskExecutor.submit(() -> runDeployment(taskId, fileId, configId, deploymentArgs));
        } catch (RuntimeException ex) {
            updateStatus(taskId, "FAILED", 100, "部署任务提交失败", true, null, ex.getMessage());
            throw ex;
        }
        return status;
    }

    /**
     * 订阅指定部署任务的进度与实时日志。
     *
     * @param taskId 部署任务ID
     * @return SSE 事件推送器
     */
    @Override
    public SseEmitter subscribe(String taskId) {
        DeploymentTaskStatus status = getTask(taskId)
                .orElseThrow(() -> new RuntimeException("Deployment task not found: " + taskId));

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MILLIS);
        emitters.computeIfAbsent(taskId, key -> new CopyOnWriteArrayList<>()).add(emitter);

        emitter.onCompletion(() -> cleanupEmitter(taskId, emitter));
        emitter.onTimeout(() -> {
            cleanupEmitter(taskId, emitter);
            emitter.complete();
        });
        emitter.onError(ex -> cleanupEmitter(taskId, emitter));

        sendEvent(emitter, "progress", status);
        replayLogs(taskId, emitter);
        if (status.isCompleted()) {
            cleanupEmitter(taskId, emitter);
            emitter.complete();
            return emitter;
        }
        startHeartbeat(taskId, emitter);
        return emitter;
    }

    /**
     * 判断内存或持久化存储中是否存在任务。
     *
     * @param taskId 部署任务ID
     * @return 任务存在时返回 true
     */
    @Override
    public boolean exists(String taskId) {
        return getTask(taskId).isPresent();
    }

    /**
     * 从内存或数据库查询任务状态。
     *
     * @param taskId 部署任务ID
     * @return 存在时返回任务状态
     */
    @Override
    public Optional<DeploymentTaskStatus> getTask(String taskId) {
        DeploymentTaskStatus inMemory = tasks.get(taskId);
        if (inMemory != null) {
            return Optional.of(inMemory);
        }
        DeploymentTask persisted = deploymentTaskMapper.selectById(taskId);
        return persisted == null ? Optional.empty() : Optional.of(toStatus(persisted));
    }

    @PreDestroy
    public void shutdown() {
        taskExecutor.shutdownNow();
        scheduler.shutdownNow();
    }

    private void runDeployment(String taskId, Long fileId, Long configId, String deploymentArgs) {
        try {
            updateStatus(taskId, "RUNNING", 5, "正在初始化发布任务", false, null, null);
            DeployHistory history = deployHistoryService.createDeployment(fileId, configId,
                    (progress, message) -> updateStatus(taskId, "RUNNING", progress, message, false, null, null),
                    line -> publishLog(taskId, line), deploymentArgs);

            updateStatus(taskId, "SUCCESS", 100, "发布完成", true, history.getId(), null);
        } catch (Exception ex) {
            log.error("Deployment task {} failed", taskId, ex);
            String friendlyError = resolveFriendlyError(ex);
            try {
                updateStatus(taskId, "FAILED", 100, friendlyError, true, null, friendlyError);
            } catch (Exception persistenceException) {
                log.error("Failed to persist terminal state for deployment task {}", taskId, persistenceException);
            }
        } finally {
            scheduler.schedule(() -> cleanupTask(taskId), TASK_RETENTION_MINUTES, TimeUnit.MINUTES);
        }
    }

    private String resolveFriendlyError(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof DeployHistoryServiceImpl.DeploymentExecutionException) {
                return ((DeployHistoryServiceImpl.DeploymentExecutionException) current).getUserMessage();
            }
            if (current.getMessage() != null && !current.getMessage().trim().isEmpty()) {
                return current.getMessage();
            }
            current = current.getCause();
        }
        return "发布失败，请检查服务器环境和发布配置";
    }

    private void updateStatus(String taskId,
                              String state,
                              int progress,
                              String message,
                              boolean completed,
                              Long deploymentId,
                              String error) {
        DeploymentTaskStatus status = tasks.get(taskId);
        if (status == null) {
            return;
        }

        status.setState(state);
        status.setProgress(progress);
        status.setMessage(message);
        status.setCompleted(completed);
        if (deploymentId != null) {
            status.setDeploymentId(deploymentId);
        }
        status.setError(error);
        persistStatus(status);

        publishStatus(taskId, status);
    }

    private void publishStatus(String taskId, DeploymentTaskStatus status) {
        List<SseEmitter> taskEmitters = emitters.get(taskId);
        if (taskEmitters == null || taskEmitters.isEmpty()) {
            return;
        }

        taskEmitters.forEach(emitter -> sendEvent(emitter, "progress", status));
        if (status.isCompleted()) {
            taskEmitters.forEach(SseEmitter::complete);
        }
    }

    private void publishLog(String taskId, String line) {
        DeploymentLogEvent logEvent = new DeploymentLogEvent(taskId, line, System.currentTimeMillis());
        taskLogs.computeIfAbsent(taskId, key -> new CopyOnWriteArrayList<>()).add(logEvent);
        List<SseEmitter> taskEmitters = emitters.get(taskId);
        if (taskEmitters == null || taskEmitters.isEmpty()) {
            return;
        }

        taskEmitters.forEach(emitter -> sendEvent(emitter, "log", logEvent));
    }

    private void replayLogs(String taskId, SseEmitter emitter) {
        List<DeploymentLogEvent> logs = taskLogs.get(taskId);
        if (logs == null || logs.isEmpty()) {
            return;
        }

        logs.forEach(logEvent -> sendEvent(emitter, "log", logEvent));
    }

    private void sendEvent(SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
        } catch (IOException ex) {
            log.debug("Failed to send SSE event {}", eventName, ex);
            emitter.completeWithError(ex);
            heartbeats.computeIfPresent(emitter, (key, future) -> {
                future.cancel(true);
                return null;
            });
        }
    }

    private void startHeartbeat(String taskId, SseEmitter emitter) {
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() -> {
            DeploymentTaskStatus status = tasks.get(taskId);
            if (status == null || status.isCompleted()) {
                cleanupEmitter(taskId, emitter);
                emitter.complete();
                return;
            }
            sendEvent(emitter, "heartbeat", System.currentTimeMillis());
        }, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        heartbeats.put(emitter, future);
    }

    private void cleanupEmitter(String taskId, SseEmitter emitter) {
        List<SseEmitter> taskEmitters = emitters.get(taskId);
        if (taskEmitters != null) {
            taskEmitters.remove(emitter);
            if (taskEmitters.isEmpty()) {
                emitters.remove(taskId);
            }
        }

        ScheduledFuture<?> future = heartbeats.remove(emitter);
        if (future != null) {
            future.cancel(true);
        }
    }

    private void cleanupTask(String taskId) {
        tasks.remove(taskId);
        taskLogs.remove(taskId);
        List<SseEmitter> taskEmitters = emitters.remove(taskId);
        if (taskEmitters != null) {
            taskEmitters.forEach(SseEmitter::complete);
        }
    }

    private DeploymentTask toEntity(DeploymentTaskStatus status) {
        DeploymentTask task = new DeploymentTask();
        task.setTaskId(status.getTaskId());
        task.setFileId(status.getFileId());
        task.setConfigId(status.getConfigId());
        task.setFileName(status.getFileName());
        task.setState(status.getState());
        task.setProgress(status.getProgress());
        task.setMessage(status.getMessage());
        task.setError(status.getError());
        task.setDeploymentId(status.getDeploymentId());
        if (status.isCompleted()) {
            task.setFinishTime(LocalDateTime.now());
        }
        return task;
    }

    private DeploymentTaskStatus toStatus(DeploymentTask task) {
        boolean completed = "SUCCESS".equals(task.getState())
                || "FAILED".equals(task.getState())
                || "INTERRUPTED".equals(task.getState());
        return new DeploymentTaskStatus(
                task.getTaskId(),
                task.getFileId(),
                task.getConfigId(),
                task.getFileName(),
                task.getState(),
                task.getProgress(),
                task.getMessage(),
                completed,
                task.getDeploymentId(),
                task.getError()
        );
    }

    private void persistStatus(DeploymentTaskStatus status) {
        DeploymentTask task = toEntity(status);
        if (deploymentTaskMapper.updateById(task) == 0) {
            throw new IllegalStateException("部署任务状态保存失败: " + status.getTaskId());
        }
    }

    private void cleanupPersistedTasks() {
        try {
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(PERSISTED_TASK_RETENTION_DAYS);
            deploymentTaskMapper.deleteFinishedBefore(cutoff);
        } catch (Exception ex) {
            log.warn("Failed to clean persisted deployment tasks", ex);
        }
    }
}
