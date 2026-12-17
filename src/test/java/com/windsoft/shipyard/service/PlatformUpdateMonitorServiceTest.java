package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.DeploymentTask;
import com.windsoft.shipyard.exception.ResourceNotFoundException;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.DeploymentTaskMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 独立平台更新监视的日志边界、历史兼容和跨业务隔离测试
 */
class PlatformUpdateMonitorServiceTest {
    @TempDir Path directory;
    private DeployConfigService configs;
    private DeploymentTaskMapper tasks;
    private DeployHistoryMapper histories;
    private PlatformUpdateMonitorService monitor;

    @BeforeEach
    void setUp() {
        configs = mock(DeployConfigService.class);
        tasks = mock(DeploymentTaskMapper.class);
        histories = mock(DeployHistoryMapper.class);
        PlatformUpdateSettingsService settings = mock(PlatformUpdateSettingsService.class);
        when(settings.getSettings()).thenReturn(new PlatformUpdateSettings("shipyard-server.jar", directory.toString(), "echo start"));
        DeployConfig config = new DeployConfig(); config.setId(2L); config.setCode(PlatformUpdateSettingsService.CONFIG_CODE);
        when(configs.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.of(config));
        when(tasks.selectList(any())).thenReturn(Collections.emptyList());
        when(histories.findByConfigIdOrderByDeployTimeDesc(2L, 20)).thenReturn(Collections.emptyList());
        monitor = new PlatformUpdateMonitorService(configs, tasks, histories, mock(DeploymentTaskService.class), settings);
    }

    @Test
    void historicalSuccessMessageIsNotTreatedAsAnErrorAndLogsAreBounded() {
        DeployHistory history = new DeployHistory(); history.setId(5L); history.setConfigId(2L);
        history.setFileName("shipyard-server.jar"); history.setStatus("SUCCESS");
        history.setErrorMessage("发布完成"); history.setDeployTime(LocalDateTime.now());
        history.setLogPath(String.join("", Collections.nCopies(70000, "x")) + "尾部");
        when(histories.findByConfigIdOrderByDeployTimeDesc(2L, 20)).thenReturn(Collections.singletonList(history));
        when(histories.selectById(5L)).thenReturn(history);
        List<?> records = (List<?>) monitor.activity().get("records");
        assertNull(((Map<?, ?>) records.get(0)).get("error"));
        String log = monitor.logs("history:5");
        assertEquals(65536, log.length()); assertTrue(log.endsWith("尾部"));
    }

    @Test
    void rejectsForeignTasksHistoriesAndMalformedIdentifiers() {
        DeploymentTask task = new DeploymentTask(); task.setConfigId(1L);
        when(tasks.selectById("business")).thenReturn(task);
        DeployHistory history = new DeployHistory(); history.setConfigId(1L);
        when(histories.selectById(1L)).thenReturn(history);
        for (String id : Arrays.asList("task:business", "history:1", "history:../secret", "../secret", "task:missing")) {
            assertThrows(ResourceNotFoundException.class, () -> monitor.logs(id));
        }
    }

    @Test
    void readsOnlyTheFixedStartupFileAndCapsItsTail() throws Exception {
        assertEquals("", monitor.startupLog());
        Files.write(directory.resolve("unrelated.log"), "private".getBytes(StandardCharsets.UTF_8));
        assertEquals("", monitor.startupLog());
        String content = String.join("", Collections.nCopies(7000, "older output\n")) + "latest startup output\n";
        Files.write(directory.resolve("quick-deploy-self-update.log"), content.getBytes(StandardCharsets.UTF_8));
        String result = monitor.startupLog();
        assertTrue(result.getBytes(StandardCharsets.UTF_8).length <= 65536);
        assertTrue(result.endsWith("latest startup output\n"));
        assertFalse(result.contains("private"));
    }

    @Test
    void unconfiguredPlatformShowsNoActivityRatherThanBusinessRecords() {
        when(configs.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.empty());
        Map<String, Object> activity = monitor.activity();
        assertTrue(((List<?>) activity.get("records")).isEmpty());
        assertNull(activity.get("lastUpdatedAt"));
        verifyNoInteractions(tasks, histories);
    }

    @Test
    void reportsLastSuccessfulCompletionIndependentlyOfTheRecentRecords() {
        LocalDateTime finished = LocalDateTime.of(2026, 11, 21, 9, 30);
        DeploymentTask successful = new DeploymentTask();
        successful.setFinishTime(finished);
        when(tasks.selectOne(any())).thenReturn(successful);
        DeployHistory legacy = new DeployHistory();
        legacy.setDeployTime(finished.minusDays(1));
        when(histories.selectOne(any())).thenReturn(legacy);

        Map<String, Object> activity = monitor.activity();
        assertTrue(((List<?>) activity.get("records")).isEmpty());
        assertEquals(finished.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(), activity.get("lastUpdatedAt"));
    }
}
