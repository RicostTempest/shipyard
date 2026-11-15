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
