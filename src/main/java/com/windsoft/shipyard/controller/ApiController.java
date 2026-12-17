package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.dto.ArtifactBuildSource;

import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.windsoft.base.core.response.PageQuery;
import com.windsoft.shipyard.dto.PagedResult;
import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.service.DeploymentTaskService;
import com.windsoft.shipyard.service.DeploymentCommandArguments;
import com.windsoft.shipyard.service.AgentReleaseEventService;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.UploadedFileService;
import com.windsoft.shipyard.service.PlatformUpdateSettingsService;
import com.windsoft.shipyard.service.impl.DeployHistoryServiceImpl;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.validation.Valid;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * @author xiesong
 * @date 2025/11/13
 * @description 系统集中API
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ApiController {

    private static final DateTimeFormatter DISPLAY_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String SHA_256_PATTERN = "(?i)[0-9a-f]{64}";
    private static final String INSTANCE_ID = UUID.randomUUID().toString();

    private final DeployConfigService configService;
    private final UploadedFileService fileService;
    private final DeployHistoryService historyService;
    private final DeploymentTaskService deploymentTaskService;
    private final AgentReleaseEventService agentReleaseEventService;
    private final PlatformUpdateSettingsService platformUpdateSettingsService;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.windsoft.shipyard.service.ProjectConsoleService projectConsoleService;

    /**
     * 查询平台面向自动化客户端开放的发布能力。
     *
     * @return 平台能力标识与接口版本，包含文件管理接口位置
     */
    @GetMapping("/capabilities")
    public Map<String, Object> getCapabilities() {
        Map<String, Object> capabilities = new HashMap<>(16);
        capabilities.put("releaseApiVersion", 1);
        capabilities.put("managementApiVersion", 2);
        capabilities.put("managementApiBasePath", "/api/v2");
        capabilities.put("atomicArtifactRelease", true);
        capabilities.put("deploymentArguments", true);
        capabilities.put("deploymentArgumentsPlaceholder", DeploymentCommandArguments.PLACEHOLDER);
        capabilities.put("sha256Verification", true);
        capabilities.put("agentReleaseEvents", true);
        capabilities.put("platformUpdateMonitor", true);
        capabilities.put("platformUpdateAdminOnly", true);
        capabilities.put("projectLogQuery", true);
        capabilities.put("fileManagement", true);
        capabilities.put("fileManagementApiBasePath", "/api/v2/file-manager");
        capabilities.put("instanceId", INSTANCE_ID);
        return capabilities;
    }

    /**
     * 订阅由智能体或自动化客户端创建的发布任务。
     *
     * @return 持续推送新发布任务的SSE连接
     */
    @GetMapping(value = "/releases/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribeAgentReleases() {
        return agentReleaseEventService.subscribe();
    }

    /**
     * 读取平台自身更新的动态设置。
     *
     * @return 平台包名称、上传位置和启动脚本
     */
    @GetMapping("/platform-update/settings")
    public PlatformUpdateSettings getPlatformUpdateSettings() {
        return platformUpdateSettingsService.getSettings();
    }

    /**
     * 保存平台自身更新的动态设置。
     *
     * @param settings 平台包名称、上传位置和启动脚本
     * @return 已规范化并生效的平台更新设置
     * @throws ResponseStatusException 设置内容无效时抛出
     */
    @PutMapping("/platform-update/settings")
    public PlatformUpdateSettings updatePlatformUpdateSettings(@Valid @RequestBody PlatformUpdateSettings settings) {
        try {
            return platformUpdateSettingsService.saveSettings(settings);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping("/configs")
    public List<DeployConfig> getAllConfigs() {
        return configService.getAllConfigs();
    }

    @GetMapping("/configs/{id}")
    public ResponseEntity<DeployConfig> getConfigById(@PathVariable Long id) {
        Optional<DeployConfig> config = configService.getConfigById(id);
        return config.map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 解析前端部署配置编码，未命中编码时允许纯数字引用回退配置主键。
     *
     * @param deployConfigCode 对外部署配置编码或兼容主键ID
     * @return 解析后的前端部署配置
     */
    @GetMapping("/frontend/configs/resolve/{deployConfigCode}")
    public ResponseEntity<DeployConfig> resolveFrontendConfig(@PathVariable String deployConfigCode) {
        return ResponseEntity.ok(requireFrontendConfig(deployConfigCode));
    }

    @GetMapping("/configs/{id}/files")
    public ResponseEntity<List<UploadedFile>> getConfigFiles(@PathVariable Long id) {
        if (!configService.getConfigById(id).isPresent()) {
            return ResponseEntity.notFound().build();
        }

        List<UploadedFile> files = fileService.getFilesByConfigId(id, 5);
        files.forEach(this::enrichUploadedFile);
        return ResponseEntity.ok(files);
    }

    @GetMapping("/configs/{id}/deployments")
    public ResponseEntity<List<DeployHistory>> getConfigDeployments(@PathVariable Long id) {
        if (!configService.getConfigById(id).isPresent()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(historyService.getDeploymentsByConfigId(id, 10));
    }

    /**
     * 为旧客户端提供零基页码的数据库分页适配。
     *
     * @param id 部署配置主键
     * @param page 兼容零基页码
     * @param size 每页数量，兼容上限为二十
     * @return 旧格式分页数据或配置不存在状态
     */
    @GetMapping("/configs/{id}/deployments/page")
    public ResponseEntity<PagedResult<DeployHistory>> getConfigDeploymentsPage(
            @PathVariable Long id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        if (!configService.getConfigById(id).isPresent()) {
            return ResponseEntity.notFound().build();
        }

        PageQuery query = new PageQuery();
        query.setCurrent(Math.min((long) Math.max(page, 0) + 1, Integer.MAX_VALUE));
        query.setSize(Math.max(1, Math.min(size, 20)));
        IPage<DeployHistory> result = historyService.getDeploymentPageByConfigId(id, query);
        return ResponseEntity.ok(new PagedResult<>(result.getRecords(), result.getCurrent() < result.getPages()));
    }

    @PostMapping("/configs")
    public ResponseEntity<DeployConfig> createConfig(@Valid @RequestBody DeployConfig config) {
        try {
            DeployConfig savedConfig = configService.saveConfig(config);
            return ResponseEntity.status(HttpStatus.CREATED).body(savedConfig);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @PutMapping("/configs/{id}")
    public ResponseEntity<DeployConfig> updateConfig(
            @PathVariable Long id,
            @Valid @RequestBody DeployConfig config) {
        if (!configService.getConfigById(id).isPresent()) {
            return ResponseEntity.notFound().build();
        }
        try {
            config.setId(id);
            DeployConfig updatedConfig = configService.saveConfig(config);
            return ResponseEntity.ok(updatedConfig);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @DeleteMapping("/configs/{id}")
    public ResponseEntity<Void> deleteConfig(@PathVariable Long id) {
        if (!configService.getConfigById(id).isPresent()) {
            return ResponseEntity.notFound().build();
        }
        configService.deleteConfig(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/configs/match/{fileName}")
    public ResponseEntity<DeployConfig> findMatchingConfig(@PathVariable String fileName) {
        DeployConfig config = configService.findMatchingConfig(fileName);
        return config != null ? ResponseEntity.ok(config) : ResponseEntity.noContent().build();
    }

    /**
     * 上传部署文件，可显式指定部署配置。
     *
     * @param file 上传文件
     * @param configId 指定部署配置ID，未传时沿用文件名自动匹配
     * @return 已保存文件或校验错误
     */
    @PostMapping("/files")
    public ResponseEntity<?> uploadFile(@RequestParam("file") MultipartFile file,
                                        @RequestParam(required = false) Long configId) {
        try {
            UploadedFile uploadedFile = fileService.saveFile(file, configId);
            enrichUploadedFile(uploadedFile);
            return ResponseEntity.status(HttpStatus.CREATED).body(uploadedFile);
        } catch (IllegalArgumentException ex) {
            Map<String, String> error = new HashMap<>(2);
            error.put("message", ex.getMessage());
            return ResponseEntity.badRequest().body(error);
        }
    }

    /**
     * 使用对外配置编码上传前端部署文件，解析后继续调用原ID驱动上传服务。
     *
     * @param file 前端ZIP部署文件
     * @param deployConfigCode 对外部署配置编码或兼容主键ID
     * @return 已保存文件或校验错误
     */
    @PostMapping("/frontend/files")
    public ResponseEntity<?> uploadFrontendFile(@RequestParam("file") MultipartFile file,
                                                 @RequestParam String deployConfigCode) {
        DeployConfig config = requireFrontendConfig(deployConfigCode);
        try {
            UploadedFile uploadedFile = fileService.saveFile(file, config.getId());
            enrichUploadedFile(uploadedFile);
            return ResponseEntity.status(HttpStatus.CREATED).body(uploadedFile);
        } catch (IllegalArgumentException ex) {
            Map<String, String> error = new HashMap<>(2);
            error.put("message", ex.getMessage());
            return ResponseEntity.badRequest().body(error);
        }
    }

    /**
     * 校验制品摘要并原子创建异步发布任务。
     *
     * @param file 待发布的打包制品
     * @param deployConfig 部署配置编码、兼容ID或唯一配置名称
     * @param sha256 客户端计算的制品SHA-256
     * @param deploymentArgs 客户端已拼接的 sh 启动参数，替换命令中的 {{DEPLOY_ARGS}}，省略时为空
     * @param source 发起发布的智能体或自动化客户端标识
     * @param gitBranch 可选打包分支
     * @param gitCommit 可选完整 Git 提交
     * @return 已创建的异步发布任务
     * @throws ResponseStatusException 配置无效、摘要不一致或任务创建失败时抛出
     */
    @PostMapping(value = "/releases", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DeploymentTaskStatus> createRelease(
            @RequestParam("file") MultipartFile file,
            @RequestParam String deployConfig,
            @RequestParam String sha256,
            @RequestParam(required = false) String deploymentArgs,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String gitBranch,
            @RequestParam(required = false) String gitCommit) {
        DeployConfig config = requireDeployConfig(deployConfig);
        requireBusinessConfig(config.getId());
        try {
            DeploymentCommandArguments.validate(config, deploymentArgs,
                    projectConsoleService != null && !projectConsoleService.command(config.getId()).isEmpty());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
        validateSha256(file, sha256);

        UploadedFile uploadedFile = null;
        try {
            uploadedFile = gitBranch == null && gitCommit == null ? fileService.saveFile(file, config.getId())
                    : fileService.saveFile(file, config.getId(), gitBranch, gitCommit,
                            "tauri-workbench".equals(source) ? ArtifactBuildSource.WORKBENCH : ArtifactBuildSource.MANUAL);
            DeploymentTaskStatus taskStatus = deploymentTaskService.startDeployment(
                    uploadedFile.getId(),
                    config.getId(),
                    deploymentArgs == null ? "" : deploymentArgs
            );
            agentReleaseEventService.publish(taskStatus, source);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(taskStatus);
        } catch (IllegalArgumentException | DeployHistoryServiceImpl.DeploymentExecutionException ex) {
            discardReleaseFile(uploadedFile);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            discardReleaseFile(uploadedFile);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "发布任务创建失败", ex);
        }
    }

    @DeleteMapping("/files/{id}")
    public ResponseEntity<Void> deleteFile(@PathVariable Long id) {
        if (!fileService.getFileById(id).isPresent()) {
            return ResponseEntity.notFound().build();
        }
        fileService.deleteFile(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 部署应用
     * @param fileId 文件ID
     * @param configId 配置ID
     * @return 部署记录
     */
    @PostMapping("/deploy")
    public ResponseEntity<?> deployApplication(
            @RequestParam Long fileId,
            @RequestParam Long configId) {
        try {
            requireBusinessConfig(configId);
            DeployHistory deployment = historyService.createDeployment(fileId, configId);
            return ResponseEntity.status(HttpStatus.CREATED).body(deployment);
        } catch (DeployHistoryServiceImpl.DeploymentExecutionException ex) {
            Map<String, String> error = new HashMap<>(2);
            error.put("message", ex.getUserMessage());
            return ResponseEntity.badRequest().body(error);
        }
    }

    /**
     * 从兼容入口发起普通项目异步发布，平台更新仅接受独立更新入口。
     * @param fileId 已上传制品主键
     * @param configId 普通项目配置主键
     * @return HTTP 202 的异步任务或参数错误
     * @throws ResponseStatusException 请求指向平台内部更新配置时抛出
     */
    @PostMapping("/deploy/async")
    public ResponseEntity<?> deployApplicationAsync(
            @RequestParam Long fileId,
            @RequestParam Long configId) {
        try {
            requireBusinessConfig(configId);
            DeploymentTaskStatus taskStatus = deploymentTaskService.startDeployment(fileId, configId);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(taskStatus);
        } catch (IllegalArgumentException | DeployHistoryServiceImpl.DeploymentExecutionException ex) {
            Map<String, String> error = new HashMap<>(2);
            error.put("message", ex.getMessage());
            return ResponseEntity.badRequest().body(error);
        }
    }

    /**
     * 使用对外配置编码创建前端异步部署任务，解析后继续调用原ID驱动任务服务。
     *
     * @param fileId 上传文件ID
     * @param deployConfigCode 对外部署配置编码或兼容主键ID
     * @return 已创建的异步部署任务
     */
    @PostMapping("/frontend/deploy/async")
    public ResponseEntity<?> deployFrontendApplicationAsync(
            @RequestParam Long fileId,
            @RequestParam String deployConfigCode) {
        DeployConfig config = requireFrontendConfig(deployConfigCode);
        try {
            DeploymentTaskStatus taskStatus = deploymentTaskService.startDeployment(fileId, config.getId());
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(taskStatus);
        } catch (IllegalArgumentException | DeployHistoryServiceImpl.DeploymentExecutionException ex) {
            Map<String, String> error = new HashMap<>(2);
            error.put("message", ex.getMessage());
            return ResponseEntity.badRequest().body(error);
        }
    }

    /**
     * 订阅普通部署任务进度，拒绝旧链接将平台更新内容带回任务气泡。
     * @param taskId 普通部署任务标识
     * @return 实时任务事件流
     * @throws ResponseStatusException 任务不存在或属于独立平台更新业务
     */
    @GetMapping(value = "/deploy/progress/{taskId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribeDeploymentProgress(@PathVariable String taskId) {
        if (!deploymentTaskService.exists(taskId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Deployment task not found: " + taskId);
        }
        deploymentTaskService.getTask(taskId).ifPresent(task -> requireBusinessConfig(task.getConfigId()));
        return deploymentTaskService.subscribe(taskId);
    }

    /**
     * 查询异步部署任务当前或最终状态。
     *
     * @param taskId 部署任务ID
     * @return 任务状态，不存在时返回 404
     */
    @GetMapping("/deploy/tasks/{taskId}")
    public ResponseEntity<DeploymentTaskStatus> getDeploymentTask(@PathVariable String taskId) {
        return deploymentTaskService.getTask(taskId)
                .filter(task -> !configService.getConfigById(task.getConfigId()).map(config ->
                    com.windsoft.shipyard.service.PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())).orElse(false))
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/deployments")
    public List<DeployHistory> getAllDeployments() {
        return historyService.getAllDeployments();
    }

    /**
     * 检验正则表达式匹配
     * @param pattern 正则表达式
     * @param filename 文件名称
     * @return 匹配结果
     */
    @PostMapping("/test-pattern")
    public ResponseEntity<Map<String, Boolean>> testPattern(
            @RequestParam String pattern,
            @RequestParam String filename) {
        boolean isMatch = false;
        try {
            java.util.regex.Pattern regex = java.util.regex.Pattern.compile(pattern);
            isMatch = regex.matcher(filename).matches();
        } catch (Exception e) {
            // 忽略无效的正则表达式
        }

        Map<String, Boolean> result = new HashMap<>(2);
        result.put("match", isMatch);
        return ResponseEntity.ok(result);
    }

    private void enrichUploadedFile(UploadedFile file) {
        file.setUploadTimeText(formatDateTime(file.getUploadTime()));
        file.setStatus(UploadedFile.FileStatus.normalizeDisplay(file.getStatus()));
    }

    private DeployConfig requireFrontendConfig(String deployConfigCode) {
        DeployConfig config = configService.resolveConfigReference(deployConfigCode)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "部署配置不存在: " + deployConfigCode
                ));
        if (DeployConfig.DeployType.fromCode(config.getDeployType()) != DeployConfig.DeployType.FRONTEND) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该接口仅支持前端部署配置");
        }
        return config;
    }

    private DeployConfig requireDeployConfig(String reference) {
        Optional<DeployConfig> resolved = configService.resolveConfigReference(reference);
        if (resolved.isPresent()) {
            return resolved.get();
        }
        List<DeployConfig> namedConfigs = configService.getAllConfigs().stream()
                .filter(config -> reference.equals(config.getName()))
                .collect(java.util.stream.Collectors.toList());
        if (namedConfigs.size() == 1) {
            return namedConfigs.get(0);
        }
        if (namedConfigs.size() > 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "部署配置名称不唯一，请使用配置编码或ID");
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "部署配置不存在: " + reference);
    }

    private void validateSha256(MultipartFile file, String expectedSha256) {
        if (expectedSha256 == null || !expectedSha256.matches(SHA_256_PATTERN)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SHA-256格式无效");
        }
        try (InputStream inputStream = file.getInputStream()) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = inputStream.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            String actualSha256 = toHex(digest.digest());
            if (!actualSha256.equalsIgnoreCase(expectedSha256)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "制品SHA-256校验失败");
            }
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法校验制品SHA-256", ex);
        }
    }

    private String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format("%02x", value & 0xff));
        }
        return result.toString();
    }

    private void discardReleaseFile(UploadedFile uploadedFile) {
        if (uploadedFile != null && uploadedFile.getId() != null) {
            fileService.deleteFile(uploadedFile.getId());
        }
    }

    private String formatDateTime(LocalDateTime dateTime) {
        return dateTime == null ? "" : DISPLAY_TIME_FORMATTER.format(dateTime);
    }
    private void requireBusinessConfig(Long configId) {
        configService.getConfigById(configId).ifPresent(config -> {
            if (com.windsoft.shipyard.service.PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请在环境准备中执行平台更新");
            }
        });
    }
}
