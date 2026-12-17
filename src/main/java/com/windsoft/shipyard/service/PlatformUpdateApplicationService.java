package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.jar.JarFile;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 平台更新配置、有效 JAR 上传与全局空闲约束的业务编排
 */
@Service
public class PlatformUpdateApplicationService {
    private final DeploymentAdmissionService admission;
    private final PlatformUpdateSettingsService settings;
    private final DeployConfigService configs;
    private final UploadedFileService files;
    private final DeploymentTaskService tasks;
    private final PlatformDatabaseUpgrade databaseUpgrade;
    private final ReentrantLock updateChannel = new ReentrantLock();

    /** 创建平台更新编排服务。
     * @param admission 全局发布互斥
     * @param settings 更新配置
     * @param configs 部署配置
     * @param files 制品存储
     * @param tasks 异步发布队列
     * @param databaseUpgrade 平台数据库升级清单校验
     */
    public PlatformUpdateApplicationService(DeploymentAdmissionService admission, PlatformUpdateSettingsService settings,
            DeployConfigService configs, UploadedFileService files, DeploymentTaskService tasks,
            PlatformDatabaseUpgrade databaseUpgrade) {
        this.admission = admission; this.settings = settings; this.configs = configs; this.files = files; this.tasks = tasks;
        this.databaseUpgrade = databaseUpgrade;
    }

    /** 在平台空闲时保存更新配置，防止执行期间更改目的路径。
     * @param input 用户配置 @return 已保存配置
     */
    public PlatformUpdateSettings save(PlatformUpdateSettings input) {
        lockUpdateChannel();
        try {
            synchronized (admission) {
                admission.requireUpdateAllowed();
                return settings.saveSettings(input);
            }
        } finally {
            updateChannel.unlock();
        }
    }

    /** 查询上传及更新按钮状态。 @return 全局活动任务数和允许更新状态 */
    public Map<String, Object> status() {
        synchronized (admission) {
            Map<String, Object> result = admission.availability();
            result.put("configured", configs.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE).isPresent());
            if (updateChannel.isLocked() && !updateChannel.isHeldByCurrentThread()) {
                result.put("updateAllowed", false);
                result.put("message", "环境组件或平台更新正在处理，请等待当前操作结束");
            }
            return result;
        }
    }

    /** 校验上传包并在空闲时进入互斥的平台更新流程，不直接在控制器执行重启。
     * @param file 平台可执行 Spring Boot JAR @return 可查看进度和日志的发布任务
     * @throws IllegalArgumentException 文件、配置、路径或包内容不满足更新要求
     * @throws IOException 无法读取上传的 JAR
     */
    public DeploymentTaskStatus upload(MultipartFile file) throws IOException {
        lockUpdateChannel();
        try {
            return submit(file);
        } finally {
            updateChannel.unlock();
        }
    }

    void beginEnvironmentImport() {
        lockUpdateChannel();
        try {
            admission.requireUpdateAllowed();
        } catch (RuntimeException error) {
            updateChannel.unlock();
            throw error;
        }
    }

    void endEnvironmentImport() { updateChannel.unlock(); }

    private void lockUpdateChannel() {
        if (!updateChannel.tryLock()) throw new ResponseStatusException(HttpStatus.CONFLICT, "已有环境导入或平台更新正在执行");
    }

    private DeploymentTaskStatus submit(MultipartFile file) throws IOException {
        synchronized (admission) {
            admission.requireUpdateAllowed();
            PlatformUpdateSettings current = settings.getSettings();
            if (file == null || file.isEmpty() || !current.getArtifactName().equals(file.getOriginalFilename()))
                throw new IllegalArgumentException("请上传名称为 " + current.getArtifactName() + " 的平台 JAR 包");
            PlatformStartupCommand.validate(current.getStartupCommand());
            if (!Paths.get(current.getUploadDirectory()).isAbsolute() || !Files.isDirectory(Paths.get(current.getUploadDirectory())))
                throw new IllegalArgumentException("上传目录无效，请先保存正确的更新配置");
            DeployConfig config = configs.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)
                    .orElseThrow(() -> new IllegalArgumentException("请先保存平台更新配置"));
            UploadedFile artifact = files.saveFile(file, config.getId());
            try {
                Path candidate = Paths.get(artifact.getPath());
                validateJar(candidate);
                try {
                    databaseUpgrade.validatePlan(candidate);
                } catch (IOException invalidPlan) {
                    throw new IllegalArgumentException(invalidPlan.getMessage(), invalidPlan);
                }
                return tasks.startDeployment(artifact.getId(), config.getId());
            } catch (IOException | RuntimeException ex) {
                files.deleteFile(artifact.getId());
                throw ex;
            }
        }
    }

    /** 校验文件是平台可执行 JAR，不入队更新。
     * @param path 待校验的制品
     * @throws IOException 文件读取失败
     * @throws IllegalArgumentException 不是平台可执行 JAR
     */
    public static void validateJar(Path path) throws IOException {
        try (JarFile jar = new JarFile(path.toFile())) {
            if (jar.getManifest() == null || jar.getEntry("BOOT-INF/classes/com/windsoft/shipyard/ShipyardApplication.class") == null)
                throw new IllegalArgumentException("上传文件不是有效的 Shipyard 平台可执行 JAR");
        }
    }
}
