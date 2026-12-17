package com.windsoft.shipyard;

import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.DeploymentTask;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.DeploymentTaskMapper;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 发布平台启动与类型化 Mapper 查询回归测试
 */
@SpringBootTest(properties = {
        "app.auth.enabled=false",
        "app.platform-update.store=target/test-data/ShipyardApplicationTests-platform-defaults.json",
        "app.database.require-existing=false",
        "spring.datasource.url=jdbc:sqlite:target/test-data/shipyard-tests.db",
        "app.upload-dir=target/test-data/uploads"
})
@Transactional(rollbackFor = Exception.class)
class ShipyardApplicationTests {

    @Autowired
    private UploadedFileMapper uploadedFileMapper;

    @Autowired
    private DeployHistoryMapper deployHistoryMapper;

    @Autowired
    private DeploymentTaskMapper deploymentTaskMapper;

    @Autowired
    private com.windsoft.shipyard.service.DeploymentTaskService deploymentTaskService;

    @Test
    void contextLoads() {
        // 测试应用上下文是否正常加载
    }

    @Test
    void fileQueriesPreserveFilteringLimitsAndMillisecondTimestamps() {
        UploadedFile first = uploadedFile("first.jar", 101L, UploadedFile.FileStatus.UN_DEPLOYED);
        UploadedFile second = uploadedFile("second.jar", 101L, UploadedFile.FileStatus.DEPLOYED);
        UploadedFile deleted = uploadedFile("deleted.jar", 101L, UploadedFile.FileStatus.DELETED);
        UploadedFile unmatched = uploadedFile("unmatched.jar", null, UploadedFile.FileStatus.UN_DEPLOYED);

        List<UploadedFile> recent = uploadedFileMapper.findRecentMatchedFiles(1);
        assertEquals(1, recent.size());
        assertEquals(second.getId(), recent.get(0).getId());
        assertEquals(second.getUploadTime(), recent.get(0).getUploadTime());
        assertEquals(2, uploadedFileMapper.findByConfigIdOrderByUploadTimeDesc(101L, -1).size());
        assertEquals(2, uploadedFileMapper.findAllByConfigIdOrderByUploadTimeDesc(101L).size());
        assertTrue(uploadedFileMapper.findRecentMatchedFiles(0).isEmpty());
        assertEquals(unmatched.getId(), uploadedFileMapper.findUnmatchedFiles().get(0).getId());
        List<UploadedFile> allFiles = uploadedFileMapper.findByStatusOrderByUploadTimeDesc();
        assertEquals(3, allFiles.size());
        assertTrue(allFiles.stream().anyMatch(file -> file.getId().equals(first.getId())));
        assertTrue(allFiles.stream().noneMatch(file -> file.getId().equals(deleted.getId())));
    }

    @Test
    void historyQueriesUseStableOrderingAndEntityTimeHandlers() {
        DeployHistory first = history("first-release", 101L);
        DeployHistory second = history("second-release", 101L);
        history("other-release", 102L);

        List<DeployHistory> histories = deployHistoryMapper.findByConfigIdOrderByDeployTimeDesc(101L, 1);
        assertEquals(1, histories.size());
        assertEquals(second.getId(), histories.get(0).getId());
        assertEquals(second.getDeployTime(), histories.get(0).getDeployTime());
        assertEquals(2, deployHistoryMapper.countByConfigId(101L));
        assertEquals(3, deployHistoryMapper.findByOrderByDeployTimeDesc().size());
        assertEquals(1, deployHistoryMapper.findRecentByDeployTimeDesc(1).size());
        assertEquals(first.getDeployTime(), deployHistoryMapper.selectById(first.getId()).getDeployTime());
    }

    @Test
    void taskCleanupOnlyDeletesFinishedTasksBeforeCutoff() {
        LocalDateTime cutoff = LocalDateTime.of(2026, 11, 15, 12, 0);
        task("old-task", cutoff.minusSeconds(1));
        task("boundary-task", cutoff);
        task("unfinished-task", null);

        long cutoffMillis = cutoff.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertEquals(1, deploymentTaskMapper.deleteFinishedBefore(cutoffMillis));
        assertNull(deploymentTaskMapper.selectById("old-task"));
        assertEquals(cutoff, deploymentTaskMapper.selectById("boundary-task").getFinishTime());
        assertNotNull(deploymentTaskMapper.selectById("unfinished-task"));
    }

    @Test
    void recentTasksExpireByFinishTimeWithoutHidingActiveOrMoreThanFiveCompletions() {
        LocalDateTime now = LocalDateTime.now();
        task("recent-window-expired", now.minusMinutes(31));
        task("recent-window-long-running", null);
        for (int index = 0; index < 6; index++) {
            String taskId = "recent-window-completed-" + index;
            task(taskId, now.minusMinutes(index + 1));
            DeploymentTask record = deploymentTaskMapper.selectById(taskId);
            record.setCreateTime(now.minusHours(2));
            deploymentTaskMapper.updateById(record);
        }
        java.util.List<com.windsoft.shipyard.dto.DeploymentTaskStatus> tasks = deploymentTaskService.recentTasks();
        assertTrue(tasks.stream().noneMatch(value -> "recent-window-expired".equals(value.getTaskId())));
        assertTrue(tasks.stream().anyMatch(value -> "recent-window-long-running".equals(value.getTaskId())));
        assertEquals(6L, tasks.stream().filter(value -> value.getTaskId().startsWith("recent-window-completed-")).count());
    }

    @Autowired
    private com.windsoft.shipyard.mapper.DeployConfigMapper configMapper;

    @Autowired
    private com.windsoft.shipyard.service.DeployConfigService configService;

    @Autowired
    private com.windsoft.shipyard.service.PlatformUpdateMonitorService updateMonitor;

    @Test
    void platformUpdatesAppearOnlyInSettingsAndSurviveOrdinaryTaskCleanup() {
        com.windsoft.shipyard.entity.DeployConfig config = new com.windsoft.shipyard.entity.DeployConfig();
        config.setCode(com.windsoft.shipyard.service.PlatformUpdateSettingsService.CONFIG_CODE);
        config.setName("平台自身更新");
        config.setDeployType("backend");
        config.setFilePattern(".*\\.jar");
        config.setDeployPath("target/test-data");
        config.setCommand("echo test");
        config.setCommandExecutor("AUTO");
        configMapper.insert(config);
        UploadedFile internal = uploadedFile("platform-update.jar", config.getId(), UploadedFile.FileStatus.DEPLOYED);
        UploadedFile business = uploadedFile("business.jar", 101L, UploadedFile.FileStatus.DEPLOYED);
        UploadedFile unmatched = uploadedFile("unmatched.jar", null, UploadedFile.FileStatus.UN_DEPLOYED);
        DeployHistory internalHistory = history("platform-history", config.getId());
        internalHistory.setLogPath("persisted update output");
        deployHistoryMapper.updateById(internalHistory);
        DeployHistory normalHistory = history("business-history", 101L);
        task("platform-private-task", LocalDateTime.now().minusDays(10));
        DeploymentTask update = deploymentTaskMapper.selectById("platform-private-task");
        update.setConfigId(config.getId());
        update.setFileId(internal.getId());
        update.setFileName("platform-update.jar");
        update.setDeploymentId(internalHistory.getId());
        deploymentTaskMapper.updateById(update);
        task("business-recent-task", LocalDateTime.now());

        assertTrue(configService.getAllConfigs().stream().noneMatch(value -> config.getId().equals(value.getId())));
        assertTrue(configService.getConfigById(config.getId()).isPresent());
        List<UploadedFile> files = uploadedFileMapper.findByStatusOrderByUploadTimeDesc();
        assertTrue(files.stream().noneMatch(value -> internal.getId().equals(value.getId())));
        assertTrue(files.stream().anyMatch(value -> business.getId().equals(value.getId())));
        assertTrue(files.stream().anyMatch(value -> unmatched.getId().equals(value.getId())));
        assertTrue(uploadedFileMapper.findRecentMatchedFiles(10).stream().noneMatch(value -> internal.getId().equals(value.getId())));
        assertTrue(deployHistoryMapper.findByOrderByDeployTimeDesc().stream().noneMatch(value -> internalHistory.getId().equals(value.getId())));
        assertTrue(deployHistoryMapper.findRecentByDeployTimeDesc(10).stream().anyMatch(value -> normalHistory.getId().equals(value.getId())));
        assertTrue(deploymentTaskService.recentTasks().stream().noneMatch(value -> "platform-private-task".equals(value.getTaskId())));
        assertTrue(deploymentTaskService.recentTasks().stream().anyMatch(value -> "business-recent-task".equals(value.getTaskId())));
        deploymentTaskMapper.deleteFinishedBefore(System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(7));
        assertNotNull(deploymentTaskMapper.selectById("platform-private-task"));
        java.util.Map<String, Object> activity = updateMonitor.activity();
        assertTrue(((Number) activity.get("startedAt")).longValue() > 0);
        List<?> records = (List<?>) activity.get("records");
        assertEquals(1, records.size());
        assertEquals("task:platform-private-task", ((java.util.Map<?, ?>) records.get(0)).get("id"));
        assertEquals("persisted update output", updateMonitor.logs("task:platform-private-task").trim());
        org.junit.jupiter.api.Assertions.assertThrows(com.windsoft.shipyard.exception.ResourceNotFoundException.class,
                () -> updateMonitor.logs("task:business-recent-task"));
        org.junit.jupiter.api.Assertions.assertThrows(com.windsoft.shipyard.exception.ResourceNotFoundException.class,
                () -> updateMonitor.logs("history:" + normalHistory.getId()));
    }

    private UploadedFile uploadedFile(String name, Long configId, UploadedFile.FileStatus status) {
        UploadedFile file = new UploadedFile();
        file.setName(name);
        file.setPath("/test-artifacts/" + name);
        file.setConfigId(configId);
        file.setStatus(status.getValue());
        file.setUploadTime(LocalDateTime.of(2026, 11, 15, 10, 0));
        uploadedFileMapper.insert(file);
        return file;
    }

    private DeployHistory history(String deployId, Long configId) {
        DeployHistory history = new DeployHistory();
        history.setDeployId(deployId);
        history.setFileId(1L);
        history.setConfigId(configId);
        history.setDeployTime(LocalDateTime.of(2026, 11, 15, 10, 0));
        history.setStatus(DeployHistory.DeployStatus.SUCCESS.name());
        deployHistoryMapper.insert(history);
        return history;
    }

    private void task(String taskId, LocalDateTime finishTime) {
        DeploymentTask task = new DeploymentTask();
        task.setTaskId(taskId);
        task.setFileId(1L);
        task.setConfigId(101L);
        task.setFileName("test.jar");
        task.setState(finishTime == null ? "RUNNING" : "SUCCESS");
        task.setFinishTime(finishTime);
        deploymentTaskMapper.insert(task);
    }
}
