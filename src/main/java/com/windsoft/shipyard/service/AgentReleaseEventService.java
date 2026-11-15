package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.AgentReleaseEvent;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * @author xiesong
 * @date 2026-08-13
 * @description 智能体发布任务的浏览器事件广播服务
 */
@Service
public class AgentReleaseEventService {

    private static final long EVENT_STREAM_TIMEOUT_MILLIS = 30L * 60L * 1000L;
    private static final long HEARTBEAT_SECONDS = 15L;
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService heartbeatExecutor = new ScheduledThreadPoolExecutor(
            1, new CustomizableThreadFactory("shipyard-release-heartbeat-"));
    private final PlatformUpdateSettingsService platformUpdateSettingsService;

    /**
     * 创建事件广播服务并启动空闲连接心跳。
     *
     * @param platformUpdateSettingsService 平台更新包名称设置服务
     */
    public AgentReleaseEventService(PlatformUpdateSettingsService platformUpdateSettingsService) {
        this.platformUpdateSettingsService = platformUpdateSettingsService;
        heartbeatExecutor.scheduleAtFixedRate(
                this::sendHeartbeats,
                HEARTBEAT_SECONDS,
                HEARTBEAT_SECONDS,
                TimeUnit.SECONDS
        );
    }

    /**
     * 订阅智能体发布任务创建事件。
     *
     * @return 用于持续接收发布事件的SSE连接
     */
    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(EVENT_STREAM_TIMEOUT_MILLIS);
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> {
            emitters.remove(emitter);
            emitter.complete();
        });
        emitter.onError(error -> emitters.remove(emitter));
        try {
            emitter.send(SseEmitter.event().name("connected").data("ready"));
        } catch (IOException ex) {
            emitters.remove(emitter);
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    /**
     * 向所有已打开平台页面广播新建的智能体发布任务。
     *
     * @param taskStatus 已创建的异步部署任务
     * @param source 发起发布的智能体或自动化客户端标识
     */
    public void publish(DeploymentTaskStatus taskStatus, String source) {
        AgentReleaseEvent event = new AgentReleaseEvent(
                taskStatus.getTaskId(),
                taskStatus.getFileId(),
                taskStatus.getConfigId(),
                taskStatus.getFileName(),
                normalizeSource(source),
                platformUpdateSettingsService.isPlatformArtifact(taskStatus.getFileName()),
                System.currentTimeMillis()
        );
        emitters.forEach(emitter -> sendReleaseEvent(emitter, event));
    }

    /**
     * 关闭事件心跳线程。
     */
    @PreDestroy
    public void shutdown() {
        heartbeatExecutor.shutdownNow();
        emitters.forEach(SseEmitter::complete);
        emitters.clear();
    }

    private String normalizeSource(String source) {
        if (source == null || source.trim().isEmpty()) {
            return "automation";
        }
        String normalized = source.trim();
        return normalized.length() > 40 ? normalized.substring(0, 40) : normalized;
    }

    private void sendReleaseEvent(SseEmitter emitter, AgentReleaseEvent event) {
        try {
            emitter.send(SseEmitter.event().name("release").data(event));
        } catch (IOException | IllegalStateException ex) {
            emitters.remove(emitter);
            emitter.complete();
        }
    }

    private void sendHeartbeats() {
        emitters.forEach(emitter -> {
            try {
                emitter.send(SseEmitter.event().name("heartbeat").data(System.currentTimeMillis()));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
                emitter.complete();
            }
        });
    }
}
