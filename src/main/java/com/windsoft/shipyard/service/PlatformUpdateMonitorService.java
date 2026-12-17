package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.windsoft.shipyard.dto.DeploymentLogEvent;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.DeploymentTask;
import com.windsoft.shipyard.exception.ResourceNotFoundException;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.DeploymentTaskMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 仅向面板设置提供平台更新进度、持久化历史及受限日志查询
 */
@Service
public class PlatformUpdateMonitorService {
    private static final int RECORD_LIMIT = 20;
    private static final int LOG_LIMIT = 65536;
    private final DeployConfigService configs;
    private final DeploymentTaskMapper tasks;
    private final DeployHistoryMapper histories;
    private final DeploymentTaskService execution;
    private final PlatformUpdateSettingsService settings;
    private final long startedAt = ManagementFactory.getRuntimeMXBean().getStartTime();

    /**
     * 创建独立平台更新监视服务，不向普通部署队列发布事件。
     * @param configs 内部更新配置定位器
     * @param tasks 持久化任务查询
     * @param histories 长期更新历史查询
     * @param execution 更新执行日志读取器
     * @param settings 更新目录设置
     */
    public PlatformUpdateMonitorService(DeployConfigService configs, DeploymentTaskMapper tasks,
            DeployHistoryMapper histories, DeploymentTaskService execution, PlatformUpdateSettingsService settings) {
        this.configs = configs; this.tasks = tasks; this.histories = histories;
        this.execution = execution; this.settings = settings;
    }

    /**
     * 查询最近二十条平台更新记录、最近成功时间和当前进程启动时间，兼容旧更新历史。
     * @return 平台更新记录、上次成功处理更新包的时间和用于判断重启的服务端时间
     */
    public Map<String, Object> activity() {
        List<Map<String, Object>> records = new ArrayList<>();
        Optional<DeployConfig> config = configs.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE);
        config.ifPresent(platform -> {
            Set<Long> linked = new HashSet<>();
            for (DeploymentTask task : tasks.selectList(new LambdaQueryWrapper<DeploymentTask>()
                    .eq(DeploymentTask::getConfigId, platform.getId())
                    .orderByDesc(DeploymentTask::getCreateTime, DeploymentTask::getTaskId).last("LIMIT " + RECORD_LIMIT))) {
                Map<String, Object> record = record("task:" + task.getTaskId(), task.getFileName(), task.getState(),
                        task.getProgress(), task.getMessage(), task.getError(), task.getCreateTime(), task.getFinishTime());
                records.add(record);
                if (task.getDeploymentId() != null) linked.add(task.getDeploymentId());
            }
            for (DeployHistory history : histories.findByConfigIdOrderByDeployTimeDesc(platform.getId(), RECORD_LIMIT)) {
                if (!linked.contains(history.getId())) records.add(record("history:" + history.getId(), history.getFileName(),
                        history.getStatus(), "SUCCESS".equals(history.getStatus()) || "FAILED".equals(history.getStatus()) ? 100 : 0,
                        "历史更新记录", "FAILED".equals(history.getStatus()) ? history.getErrorMessage() : null, history.getDeployTime(), null));
            }
        });
        records.sort(Comparator.comparingLong((Map<String, Object> row) -> (Long) row.get("createdAt")).reversed());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("startedAt", startedAt);
        result.put("serverTime", System.currentTimeMillis());
        result.put("lastUpdatedAt", config.map(platform -> lastUpdatedAt(platform.getId())).orElse(null));
        result.put("records", records.stream().limit(RECORD_LIMIT).collect(Collectors.toList()));
        return result;
    }

    private Long lastUpdatedAt(Long configId) {
        DeploymentTask task = tasks.selectOne(new LambdaQueryWrapper<DeploymentTask>()
                .eq(DeploymentTask::getConfigId, configId).eq(DeploymentTask::getState, "SUCCESS")
                .isNotNull(DeploymentTask::getFinishTime)
                .orderByDesc(DeploymentTask::getFinishTime).last("LIMIT 1"));
        DeployHistory history = histories.selectOne(new LambdaQueryWrapper<DeployHistory>()
                .eq(DeployHistory::getConfigId, configId).eq(DeployHistory::getStatus, "SUCCESS")
                .notInSql(DeployHistory::getId, "SELECT deployment_id FROM deployment_task WHERE deployment_id IS NOT NULL")
                .orderByDesc(DeployHistory::getDeployTime).last("LIMIT 1"));
        long last = Math.max(task == null ? 0 : millis(task.getFinishTime()), history == null ? 0 : millis(history.getDeployTime()));
        return last == 0 ? null : last;
    }

    /**
     * 读取指定平台更新日志；不能用普通部署任务或历史主键跨业务读取。
     * @param recordId task:任务标识 或 history:历史主键
     * @return 最多六万五千五百三十六字符的日志尾部
     * @throws ResourceNotFoundException 记录不存在或不属于平台更新
     */
    public String logs(String recordId) {
        DeployConfig config = configs.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)
                .orElseThrow(() -> new ResourceNotFoundException("平台更新记录不存在"));
        if (recordId.startsWith("task:")) {
            String taskId = recordId.substring(5);
            DeploymentTask task = tasks.selectById(taskId);
            if (task == null || !Objects.equals(config.getId(), task.getConfigId())) throw notFound();
            StringBuilder output = new StringBuilder();
            for (DeploymentLogEvent event : execution.logs(taskId)) {
                output.append(event.getLine()).append('\n');
                if (output.length() > LOG_LIMIT) output.delete(0, output.length() - LOG_LIMIT);
            }
            return output.toString();
        }
        if (recordId.startsWith("history:")) {
            try {
                DeployHistory history = histories.selectById(Long.valueOf(recordId.substring(8)));
                if (history == null || !Objects.equals(config.getId(), history.getConfigId())) throw notFound();
                String output = history.getLogPath() == null ? history.getErrorMessage() : history.getLogPath();
                return tail(output);
            } catch (NumberFormatException ex) { throw notFound(); }
        }
        throw notFound();
    }

    /**
     * 读取当前更新目录内固定启动日志的尾部，不接受客户端提供文件路径。
     * @return 固定文件最近六十四 KiB 输出；未创建时为空
     * @throws IOException 配置目录中的日志读取失败
     */
    public String startupLog() throws IOException {
        Path file = Paths.get(settings.getSettings().getUploadDirectory()).resolve("quick-deploy-self-update.log");
        if (!Files.isRegularFile(file)) return "";
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            long start = Math.max(0, input.length() - LOG_LIMIT);
            input.seek(start);
            byte[] bytes = new byte[(int) Math.min(LOG_LIMIT, input.length() - start)];
            input.readFully(bytes);
            String output = new String(bytes, StandardCharsets.UTF_8);
            return start > 0 && output.contains("\n") ? output.substring(output.indexOf('\n') + 1) : output;
        }
    }

    private Map<String, Object> record(String id, String name, String state, int progress, String message,
            String error, LocalDateTime created, LocalDateTime finished) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id); row.put("fileName", name); row.put("state", state); row.put("progress", progress);
        row.put("message", message); row.put("error", error);
        row.put("createdAt", millis(created)); row.put("finishedAt", finished == null ? null : millis(finished));
        return row;
    }

    private long millis(LocalDateTime time) { return time == null ? 0 : time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); }
    private String tail(String text) { return text == null ? "" : text.substring(Math.max(0, text.length() - LOG_LIMIT)); }
    private ResourceNotFoundException notFound() { return new ResourceNotFoundException("平台更新记录不存在"); }
}
