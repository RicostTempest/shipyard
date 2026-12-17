package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.dto.DeploymentLogEvent;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.DeploymentTask;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeploymentTaskMapper;
import com.windsoft.shipyard.service.DeploymentTaskService;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import com.windsoft.shipyard.service.UploadedFileService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.ArrayList;
import java.util.Collections;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
    private static final long RECENT_TASK_WINDOW_MINUTES = 30L;
    private static final long PERSISTED_TASK_RETENTION_DAYS = 7L;
    private static final long IDLE_WORKER_TIMEOUT_SECONDS = 60L;

    private final com.windsoft.shipyard.service.DeploymentAdmissionService admission;
    private final DeployHistoryService deployHistoryService;
    private final UploadedFileService uploadedFileService;
    private final DeploymentTaskMapper deploymentTaskMapper;
    @org.springframework.beans.factory.annotation.Autowired
    private ProjectRuntimeService runtimeService;
    private final ExecutorService taskExecutor = new ThreadPoolExecutor(
            1, 1, IDLE_WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1000), new CustomizableThreadFactory("shipyard-deployment-"),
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
     * @param admission 发布互斥准入控制器
     */
    public DeploymentTaskServiceImpl(DeployHistoryService deployHistoryService,
                                     UploadedFileService uploadedFileService,
                                     DeploymentTaskMapper deploymentTaskMapper,
                                     com.windsoft.shipyard.service.DeploymentAdmissionService admission) {
        this.admission = admission;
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
        return submit(fileId, configId, deploymentArgs, null, false);
    }

    /**
     * 使用当前原包启动，执行前重新核对项目的资源包及实例状态。
     * @param configId 项目配置主键
     * @param restart 是否替换已运行的实例
     * @return 已入队的资源包启动任务
     * @throws ResponseStatusException 当前包不可用或项目已有部署任务
     */
    @Override
    public DeploymentTaskStatus startArtifactLaunch(Long configId, boolean restart) {
        Long fileId = runtimeService.artifactForLaunch(configId, restart);
        return submit(fileId, configId, "", () -> runtimeService.prepareArtifactLaunch(configId, fileId, restart), false);
    }

    /**
     * 入队并保留用户显式选择的可启动资源包。
     *
     * @param configId 服务配置主键
     * @param fileId 所选资源包主键
     * @return 已持久化的启动任务
     * @throws ResponseStatusException 资源不可用或服务已有任务时抛出
     */
    @Override
    public DeploymentTaskStatus startSelectedArtifact(Long configId, Long fileId) {
        runtimeService.validateSelectedArtifact(configId, fileId);
        return submit(fileId, configId, "", () -> runtimeService.prepareSelectedArtifact(configId, fileId), true);
    }

    private DeploymentTaskStatus submit(Long fileId, Long configId, String deploymentArgs, Runnable prepareLaunch,
                                        boolean selectedArtifact) {
        synchronized (admission) {
        if (prepareLaunch != null) {
            Long active = deploymentTaskMapper.selectCount(new LambdaQueryWrapper<DeploymentTask>()
                    .eq(DeploymentTask::getConfigId, configId).in(DeploymentTask::getState, "PENDING", "RUNNING"));
            if (active != null && active > 0)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此服务已有排队或正在执行的部署任务");
        }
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
                prepareLaunch == null ? "已加入队列，等待顺序发布" : "已加入队列，等待启动资源包",
                false,
                null,
                null,
                System.currentTimeMillis(),
                null
        );
        admission.reserve(taskId, configId);
        try {
            if (deploymentTaskMapper.insert(toEntity(status)) != 1) throw new IllegalStateException("部署任务创建失败");
        } catch (RuntimeException ex) {
            admission.release(taskId);
            throw ex;
        }
        tasks.put(taskId, status);

        try {
            taskExecutor.submit(() -> runDeployment(taskId, fileId, configId, deploymentArgs, prepareLaunch, selectedArtifact));
        } catch (RuntimeException ex) {
            admission.release(taskId);
            updateStatus(taskId, "FAILED", 100, "部署任务提交失败", true, null, ex.getMessage());
            throw ex;
        }
        return status;
        }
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

    /**
     * 查询当前 FIFO 队列与最近三十分钟结束的任务，避免隐藏仍在执行的长任务。
     * @return 排队、执行中及结束时间位于近三十分钟内的任务
     */
    @Override
    public List<DeploymentTaskStatus> recentTasks() {
        List<DeploymentTaskStatus> result = new ArrayList<>();
        deploymentTaskMapper.selectList(new LambdaQueryWrapper<DeploymentTask>()
                .in(DeploymentTask::getState, "PENDING", "RUNNING")
                .notInSql(DeploymentTask::getConfigId, "SELECT id FROM deploy_config WHERE code = 'quick-deploy-platform'")
                .orderByAsc(DeploymentTask::getCreateTime, DeploymentTask::getTaskId))
                .forEach(task -> result.add(toStatus(task)));
        long cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(RECENT_TASK_WINDOW_MINUTES);
        deploymentTaskMapper.selectList(new LambdaQueryWrapper<DeploymentTask>()
                .notIn(DeploymentTask::getState, "PENDING", "RUNNING")
                .ge(DeploymentTask::getFinishTime, cutoff)
                .notInSql(DeploymentTask::getConfigId, "SELECT id FROM deploy_config WHERE code = 'quick-deploy-platform'")
                .orderByDesc(DeploymentTask::getFinishTime, DeploymentTask::getTaskId))
                .forEach(task -> result.add(toStatus(task)));
        return result;
    }

    /**
     * 返回内存实时日志，或已持久化的完整部署输出。
     * @param taskId 任务标识
     * @return 对应任务日志，不包含其他任务内容
     * @throws IllegalArgumentException 任务不存在时抛出
     */
    @Override
    public List<DeploymentLogEvent> logs(String taskId) {
        DeploymentTaskStatus status = getTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("部署任务不存在"));
        List<DeploymentLogEvent> live = taskLogs.get(taskId);
        if (live != null && !live.isEmpty()) {
            return new ArrayList<>(live);
        }
        String output = status.getDeploymentId() == null ? null : deployHistoryService
                .getDeploymentById(status.getDeploymentId()).map(DeployHistory::getLogPath).orElse(null);
        if (output == null || output.trim().isEmpty()) {
            output = status.getError();
        }
        return output == null || output.isEmpty() ? Collections.emptyList()
                : Collections.singletonList(new DeploymentLogEvent(taskId, output, 0L));
    }

    /** 停止部署队列和任务定时器。 */
    @PreDestroy
    public void shutdown() {
        taskExecutor.shutdownNow();
        scheduler.shutdownNow();
    }

    private void runDeployment(String taskId, Long fileId, Long configId, String deploymentArgs,
                               Runnable prepareLaunch, boolean selectedArtifact) {
        try {
            admission.beginExecution(taskId);
            BiConsumer<Integer, String> progress = (percent, message) ->
                    updateStatus(taskId, "RUNNING", percent, message, false, null, null);
            Consumer<String> output = line -> publishLog(taskId, line);
            if (prepareLaunch != null) {
                progress.accept(5, "正在核对启动资源包");
                prepareLaunch.run();
                if (selectedArtifact) {
                    deployHistoryService.launchSelectedArtifact(fileId, configId, progress, output);
                } else {
                    deployHistoryService.launchCurrentArtifact(fileId, configId, progress, output);
                }
                updateStatus(taskId, "SUCCESS", 100,
                        selectedArtifact ? "所选资源包已启动" : "当前资源包已启动", true, null, null);
            } else {
                progress.accept(5, "正在初始化发布任务");
                DeployHistory history = deployHistoryService.createDeployment(fileId, configId, progress, output, deploymentArgs);
                updateStatus(taskId, "SUCCESS", 100, "发布完成", true, history.getId(), null);
            }
        } catch (Exception ex) {
            log.error("Deployment task {} failed", taskId, ex);
            String friendlyError = resolveFriendlyError(ex);
            publishLog(taskId, friendlyError);
            Long failedHistoryId = ex instanceof DeployHistoryServiceImpl.DeploymentExecutionException
                    ? ((DeployHistoryServiceImpl.DeploymentExecutionException) ex).getDeploymentId() : null;
            try {
                updateStatus(taskId, "FAILED", 100, friendlyError, true, failedHistoryId, friendlyError);
            } catch (Exception persistenceException) {
                log.error("Failed to persist terminal state for deployment task {}", taskId, persistenceException);
            }
        } finally {
            admission.release(taskId);
            scheduler.schedule(() -> cleanupTask(taskId), TASK_RETENTION_MINUTES, TimeUnit.MINUTES);
        }
    }

    private String resolveFriendlyError(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof DeployHistoryServiceImpl.DeploymentExecutionException) {
                return ((DeployHistoryServiceImpl.DeploymentExecutionException) current).getUserMessage();
            }
            if (current instanceof ResponseStatusException && ((ResponseStatusException) current).getReason() != null)
                return ((ResponseStatusException) current).getReason();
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
        if (completed && status.getFinishedAt() == null) {
            status.setFinishedAt(System.currentTimeMillis());
        }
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
                task.getError(),
                task.getCreateTime() == null ? null : task.getCreateTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                task.getFinishTime() == null ? null : task.getFinishTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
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
