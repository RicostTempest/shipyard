package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.windsoft.base.core.response.PageQuery;
import com.windsoft.shipyard.dto.ProjectReleaseState;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.service.PlatformStartupCommand;
import com.windsoft.shipyard.service.DeploymentCommandArguments;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.PlatformDatabaseUpgrade;
import com.windsoft.shipyard.service.PlatformRestartLauncher;
import com.windsoft.shipyard.service.PlatformUpdateSettingsService;
import com.windsoft.shipyard.service.ReleaseArtifact;
import com.windsoft.shipyard.service.ProjectResourceStorage;
import com.windsoft.shipyard.service.PythonDependencyRepository;
import com.windsoft.shipyard.service.RuntimeCommandRunner;
import org.springframework.core.io.ClassPathResource;
import com.windsoft.shipyard.service.frontend.FrontendDeploymentException;
import com.windsoft.shipyard.service.frontend.FrontendDeploymentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署执行编排、历史持久化与结果展示实现
 */
@Slf4j
@Service
public class DeployHistoryServiceImpl extends ServiceImpl<DeployHistoryMapper, DeployHistory> implements DeployHistoryService {

    /**
     * 从成功部署历史读取项目基线，基线之前的独立更新不计入当前状态。
     * @return 已确认的项目基线
     */
    @Override
    public List<ProjectReleaseState> getProjectReleaseStates() {
        List<ProjectReleaseState> states = baseMapper.selectProjectReleaseStates(ReleaseArtifact.CONTENT_TYPE_PREFIX);
        states.forEach(state -> state.setBaselineVersion(ReleaseArtifact.version(state.getBaselineContentType())));
        states.removeIf(state -> state.getBaselineVersion() == null);
        return states;
    }

    private static final String JAVA_LAUNCH_PREFIX = "java -jar ";
    private static final String LINE_SEPARATOR = "\n";

    private static final DateTimeFormatter DISPLAY_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final boolean WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT)
            .contains("win");

    private final UploadedFileMapper fileMapper;
    private final DeployConfigMapper configMapper;
    private final FrontendDeploymentService frontendDeploymentService;
    private final DeploymentRecordPersistenceService deploymentRecordPersistenceService;
    private final PlatformRestartLauncher platformRestartLauncher;
    private final PlatformDatabaseUpgrade platformDatabaseUpgrade;
    private final com.windsoft.shipyard.service.DeploymentAdmissionService admission;

    @org.springframework.beans.factory.annotation.Autowired
    private com.windsoft.shipyard.service.ProjectRuntimeService projectRuntimeService;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.windsoft.shipyard.service.ProjectConsoleService projectConsoleService;
    @org.springframework.beans.factory.annotation.Autowired
    private PythonDependencyRepository dependencyRepository;
    @org.springframework.beans.factory.annotation.Autowired
    private com.windsoft.shipyard.service.ImageArtifactStore imageArtifacts;
    @org.springframework.beans.factory.annotation.Autowired
    private ProjectResourceStorage projectResourceStorage;
    @org.springframework.beans.factory.annotation.Autowired
    private RuntimeCommandRunner runtimeCommandRunner;

    /**
     * 创建部署历史与执行服务。
     *
     * @param fileMapper 上传文件数据访问接口
     * @param configMapper 部署配置数据访问接口
     * @param frontendDeploymentService 前端预发布与回滚服务
     * @param deploymentRecordPersistenceService 部署结果短事务持久化服务
     * @param platformRestartLauncher 平台自身更新异步启动器
     * @param admission 同步与异步发布共用准入控制器
     * @param platformDatabaseUpgrade 平台数据库升级备份与试跑
     */
    public DeployHistoryServiceImpl(UploadedFileMapper fileMapper,
                                    DeployConfigMapper configMapper,
                                    FrontendDeploymentService frontendDeploymentService,
                                    DeploymentRecordPersistenceService deploymentRecordPersistenceService,
                                    PlatformRestartLauncher platformRestartLauncher,
                                    com.windsoft.shipyard.service.DeploymentAdmissionService admission,
                                    PlatformDatabaseUpgrade platformDatabaseUpgrade) {
        this.admission = admission;
        this.fileMapper = fileMapper;
        this.configMapper = configMapper;
        this.frontendDeploymentService = frontendDeploymentService;
        this.deploymentRecordPersistenceService = deploymentRecordPersistenceService;
        this.platformRestartLauncher = platformRestartLauncher;
        this.platformDatabaseUpgrade = platformDatabaseUpgrade;
    }

    /**
     * 按配置及稳定排序执行数据库分页，补充页面展示字段。
     *
     * @param configId 部署配置主键
     * @param query 一基页码及单页数量
     * @return 包含总数的数据库分页结果
     * @throws IllegalArgumentException 配置主键或分页参数无效时抛出
     */
    @Override
    @Transactional(readOnly = true, rollbackFor = Exception.class)
    public IPage<DeployHistory> getDeploymentPageByConfigId(Long configId, PageQuery query) {
        if (configId == null || query == null) {
            throw new IllegalArgumentException("部署配置与分页参数不能为空");
        }
        IPage<DeployHistory> page = baseMapper.selectPage(query.toPage(),
                new LambdaQueryWrapper<DeployHistory>()
                        .eq(DeployHistory::getConfigId, configId)
                        .orderByDesc(DeployHistory::getDeployTime).orderByDesc(DeployHistory::getId));
        page.getRecords().forEach(this::enrichHistory);
        return page;
    }

    @Override
    public List<DeployHistory> getAllDeployments() {
        List<DeployHistory> histories = baseMapper.findByOrderByDeployTimeDesc();
        histories.forEach(this::enrichHistory);
        return histories;
    }

    @Override
    public List<DeployHistory> getRecentDeployments(int limit) {
        List<DeployHistory> histories = baseMapper.findRecentByDeployTimeDesc(limit);
        histories.forEach(this::enrichHistory);
        return histories;
    }

    @Override
    public List<DeployHistory> getDeploymentsByConfigId(Long configId, int limit) {
        List<DeployHistory> histories = baseMapper.findByConfigIdOrderByDeployTimeDesc(configId, limit);
        histories.forEach(this::enrichHistory);
        return histories;
    }

    @Override
    public int countDeploymentsByConfigId(Long configId) {
        return baseMapper.countByConfigId(configId);
    }

    @Override
    public Optional<DeployHistory> getDeploymentById(Long id) {
        DeployHistory history = baseMapper.selectById(id);
        if (history != null) {
            enrichHistory(history);
            return Optional.of(history);
        }
        return Optional.empty();
    }

    /**
     * 同步执行部署并记录结果。
     *
     * @param fileId 上传文件ID
     * @param configId 部署配置ID
     * @return 部署历史记录
     */
    @Override
    public DeployHistory createDeployment(Long fileId, Long configId) {
        return createDeployment(fileId, configId, null);
    }

    /**
     * 创建发布记录并回传进度。
     *
     * @param fileId 待发布文件ID
     * @param configId 发布配置ID
     * @param progressListener 发布进度监听器
     * @return 发布记录
     */
    @Override
    public DeployHistory createDeployment(Long fileId, Long configId, BiConsumer<Integer, String> progressListener) {
        return createDeployment(fileId, configId, progressListener, null);
    }

    /**
     * 创建发布记录并实时回传命令输出。
     *
     * @param fileId 待发布文件ID
     * @param configId 发布配置ID
     * @param progressListener 发布进度监听器
     * @param outputListener 命令输出监听器
     * @return 发布记录
     */
    @Override
    public DeployHistory createDeployment(Long fileId,
                                          Long configId,
                                          BiConsumer<Integer, String> progressListener,
                                          Consumer<String> outputListener) {
        return createDeployment(fileId, configId, progressListener, outputListener, "");
    }

    /**
     * 执行发布并将客户端参数注入本次启动命令，不回写云端配置。
     *
     * @param fileId 待发布文件ID
     * @param configId 发布配置ID
     * @param progressListener 发布进度监听器
     * @param outputListener 命令输出监听器
     * @param deploymentArgs 本次发布的 sh 参数片段，允许为空
     * @return 发布记录
     * @throws DeploymentExecutionException 文件、配置或命令执行无效时抛出
     * @throws IllegalArgumentException 参数未满足命令占位符契约时抛出
     */
    @Override
    public DeployHistory createDeployment(Long fileId, Long configId,
                                          BiConsumer<Integer, String> progressListener,
                                          Consumer<String> outputListener,
                                          String deploymentArgs) {
        String ticket = admission.acquireExecution(configId);
        try {
            return executeDeployment(fileId, configId, progressListener, outputListener, deploymentArgs, false, false);
        } finally {
            admission.release(ticket);
        }
    }

    /**
     * 使用已确认的后端资源包运行项目，启动失败时保留诊断记录。
     * @param fileId 已确认的资源包主键
     * @param configId 项目配置主键
     * @param progressListener 启动进度监听器
     * @param outputListener 启动输出监听器
     * @throws DeploymentExecutionException 项目不支持资源包启动或执行失败时抛出
     */
    @Override
    public void launchCurrentArtifact(Long fileId, Long configId, BiConsumer<Integer, String> progressListener,
                                      Consumer<String> outputListener) {
        launchArtifact(fileId, configId, progressListener, outputListener, false);
    }

    /**
     * 校验并启动所选资源包，将成功启动的包登记为服务的当前包。
     *
     * @param fileId 选择的资源包主键
     * @param configId 服务配置主键
     * @param progressListener 启动进度监听器
     * @param outputListener 启动输出监听器
     * @throws DeploymentExecutionException 启动或运行校验失败时抛出
     */
    @Override
    public void launchSelectedArtifact(Long fileId, Long configId, BiConsumer<Integer, String> progressListener,
                                       Consumer<String> outputListener) {
        launchArtifact(fileId, configId, progressListener, outputListener, true);
    }

    private void launchArtifact(Long fileId, Long configId, BiConsumer<Integer, String> progressListener,
                                Consumer<String> outputListener, boolean selected) {
        String ticket = admission.acquireExecution(configId);
        try {
            executeDeployment(fileId, configId, progressListener, outputListener, "", true, selected);
        } finally {
            admission.release(ticket);
        }
    }

    private DeployHistory executeDeployment(Long fileId, Long configId,
                                          BiConsumer<Integer, String> progressListener,
                                          Consumer<String> outputListener,
                                          String deploymentArgs, boolean currentArtifactLaunch, boolean selectedArtifact) {
        publishProgress(progressListener, 10, currentArtifactLaunch ? "正在校验启动参数" : "正在校验发布参数");

        UploadedFile file = fileMapper.selectById(fileId);
        if (file == null || UploadedFile.FileStatus.isDeleted(file.getStatus())) {
            throw new DeploymentExecutionException("未找到待发布文件，请刷新页面后重试");
        }
        if (file.getPath() == null || !Files.exists(Paths.get(file.getPath()))) {
            throw new DeploymentExecutionException("部署文件已被清理，请重新上传后再发布");
        }

        DeployConfig config = configMapper.selectById(configId);
        if (config == null) {
            throw new DeploymentExecutionException("未找到发布配置，请刷新页面后重试");
        }
        if (DeployConfig.DeployType.DOCKER_COMMAND.getCode().equals(config.getDeployType())) {
            throw new DeploymentExecutionException("Docker 服务使用镜像，请从服务设置导入镜像后启动或重启");
        }
        if (currentArtifactLaunch && (DeployConfig.DeployType.FRONTEND == DeployConfig.DeployType.fromCode(config.getDeployType())
                || isPlatformUpdate(config))) {
            throw new DeploymentExecutionException("此服务不支持使用当前资源包启动");
        }
        if (selectedArtifact && !configId.equals(file.getConfigId())) {
            throw new DeploymentExecutionException("所选资源包不属于当前服务");
        }
        DeploymentCommandArguments.validate(config, deploymentArgs,
                projectConsoleService != null && !projectConsoleService.command(config.getId()).isEmpty());
        validateFrontendFileConfig(file, config);

        DeployHistory history = new DeployHistory();
        history.setDeployId("DEP" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
        history.setFileId(fileId);
        history.setConfigId(configId);
        history.setFileName(file.getName());
        history.setFile(file);
        history.setConfig(config);
        history.setStatus(DeployHistory.DeployStatus.IN_PROGRESS.name());

        try {
            publishProgress(progressListener, 25, "已锁定部署文件");
            simulateDeployment(history, progressListener, outputListener, deploymentArgs, currentArtifactLaunch);
            if (currentArtifactLaunch) {
                if (selectedArtifact) {
                    try {
                        projectRuntimeService.verifySelectedArtifactStarted(configId);
                    } catch (org.springframework.web.server.ResponseStatusException ex) {
                        throw new DeploymentExecutionException(ex.getReason());
                    }
                    deploymentRecordPersistenceService.saveRuntimeArtifact(configId, fileId);
                }
                return history;
            }

            publishProgress(progressListener, 90, "正在保存发布记录");
            history.setDeployTime(LocalDateTime.now());
            history.setStatus(DeployHistory.DeployStatus.SUCCESS.name());
            history.setErrorMessage("发布完成");
            file.setStatus(UploadedFile.FileStatus.DEPLOYED.getValue());
            if (isPlatformUpdate(config)) {
                appendHistoryLog(history, "平台启动命令将在发布响应完成后异步执行");
            }
            deploymentRecordPersistenceService.saveSuccess(history, file);

            if (isPlatformUpdate(config)) {
                Path deployedJar = Paths.get(config.getDeployPath()).resolve(file.getName()).toAbsolutePath().normalize();
                platformRestartLauncher.scheduleRestart(PlatformStartupCommand.resolve(config, file.getName()), deployedJar);
                publishOutput(outputListener, "平台启动命令已安排，将自动重启并恢复连接");
            }

            enrichHistory(history);
            publishProgress(progressListener, 100, "发布完成");
            return history;
        } catch (DeploymentExecutionException ex) {
            history.setDeployTime(LocalDateTime.now());
            history.setStatus(DeployHistory.DeployStatus.FAILED.name());
            history.setErrorMessage(ex.getUserMessage());
            history.setLogPath(appendFailureMessage(history.getLogPath(), ex.getDetailMessage()));
            deploymentRecordPersistenceService.saveFailure(history);
            enrichHistory(history);
            publishProgress(progressListener, 100, ex.getUserMessage());
            ex.setDeploymentId(history.getId());
            throw ex;
        } catch (Exception ex) {
            String detail = safeMessage(ex);
            history.setDeployTime(LocalDateTime.now());
            history.setStatus(DeployHistory.DeployStatus.FAILED.name());
            history.setErrorMessage("发布失败，请检查服务器环境和发布配置");
            history.setLogPath(appendFailureMessage(history.getLogPath(), detail));
            deploymentRecordPersistenceService.saveFailure(history);
            enrichHistory(history);
            publishProgress(progressListener, 100, history.getErrorMessage());
            DeploymentExecutionException failure = new DeploymentExecutionException(history.getErrorMessage(), detail, ex);
            failure.setDeploymentId(history.getId());
            throw failure;
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteDeployment(Long id) {
        baseMapper.deleteById(id);
    }

    private void enrichHistory(DeployHistory history) {
        if (history.getFileId() != null) {
            history.setFile(fileMapper.selectById(history.getFileId()));
        }
        if (history.getConfigId() != null) {
            history.setConfig(configMapper.selectById(history.getConfigId()));
        }

        boolean fileNameMissing = history.getFileName() == null || history.getFileName().isEmpty();
        if (fileNameMissing && history.getFile() != null) {
            history.setFileName(history.getFile().getName());
        }

        String fileStatus = history.getFile() == null
                ? UploadedFile.FileStatus.DELETED.getValue()
                : history.getFile().getStatus();
        history.setFileStatus(fileStatus);
        history.setFileStatusText(UploadedFile.FileStatus.normalizeDisplay(fileStatus));
        history.setDeployTimeText(formatDateTime(history.getDeployTime()));
        history.setStatusText(resolveStatusText(history.getStatus()));
        history.setReasonText(resolveReasonText(history));
    }

    private void simulateDeployment(DeployHistory history,
                                    BiConsumer<Integer, String> progressListener,
                                    Consumer<String> outputListener, String deploymentArgs, boolean currentArtifactLaunch) {
        DeployConfig config = history.getConfig();
        UploadedFile file = history.getFile();
        DeployConfig.DeployType deployType = DeployConfig.DeployType.fromCode(config.getDeployType());

        Path sourceFile = resolveExistingPath(file.getPath(), "上传文件");
        if (projectConsoleService != null) { projectConsoleService.validateTarget(config.getId()); }
        String targetPath = projectConsoleService != null && deployType.isBuiltinScript()
                ? projectConsoleService.deploymentTarget(config) : config.getDeployPath();
        Path targetDirectory = resolveDirectoryPath(targetPath, "发布路径");

        String workingDirectory = resolveWorkingDirectory(config, targetDirectory);
        if (deployType == DeployConfig.DeployType.FREE_SCRIPT && workingDirectory == null) workingDirectory = targetDirectory.toString();
        if (deployType == DeployConfig.DeployType.FRONTEND) {
            deployFrontendPackage(history, sourceFile, targetDirectory, config, file.getName(), workingDirectory, progressListener, outputListener, deploymentArgs);
            return;
        }

        deployBackendPackage(history, sourceFile, targetDirectory, config, file.getName(), workingDirectory,
                progressListener, outputListener, deploymentArgs, currentArtifactLaunch);
    }

    private void deployBackendPackage(DeployHistory history,
                                      Path sourceFile,
                                      Path targetDirectory,
                                      DeployConfig config,
                                      String fileName,
                                      String workingDirectory,
                                      BiConsumer<Integer, String> progressListener,
                                      Consumer<String> outputListener, String deploymentArgs, boolean currentArtifactLaunch) {
        Path targetFile = targetDirectory.resolve(fileName);

        if (isPlatformUpdate(config)) {
            createDirectories(targetDirectory);
            deployPlatformPackage(history, sourceFile, targetFile, config, fileName, progressListener, outputListener);
            return;
        }
        boolean managedPython = projectConsoleService != null
                && Optional.ofNullable(projectConsoleService.profile(config.getId()))
                        .filter(profile -> "PYTHON".equals(profile.getRuntime()))
                        .map(profile -> "shipyard-python-start.sh".equals(profile.getScript())).orElse(false);
        Runnable copyPackage = () -> copyBackendPackage(sourceFile, targetFile, targetDirectory,
                progressListener, managedPython ? 65 : 45);
        if (!managedPython) {
            copyPackage.run();
        }
        runPostDeployCommand(
                history,
                config,
                fileName,
                sourceFile,
                targetFile,
                workingDirectory,
                progressListener,
                outputListener,
                deploymentArgs,
                currentArtifactLaunch,
                "正在执行后端启动命令",
                "后端部署包已复制，未配置启动命令",
                managedPython ? copyPackage : null
        );
    }

    private void copyBackendPackage(Path source, Path target, Path directory,
                                    BiConsumer<Integer, String> progress, int percent) {
        publishProgress(progress, percent, "正在复制后端部署包");
        createDirectories(directory);
        try {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | SecurityException ex) {
            throw new DeploymentExecutionException("后端部署包复制失败，请检查发布路径是否可写",
                    buildCopyFailureDetail(ex, source, target), ex);
        }
    }

    private void deployPlatformPackage(DeployHistory history, Path sourceFile, Path targetFile,
                                       DeployConfig config, String fileName,
                                       BiConsumer<Integer, String> progressListener, Consumer<String> outputListener) {
        String command;
        try {
            command = PlatformStartupCommand.resolve(config, fileName);
            platformRestartLauncher.validateRestart(command, sourceFile);
        } catch (IllegalArgumentException failure) {
            throw new DeploymentExecutionException("平台启动命令无效，请在环境准备中检查命令", safeMessage(failure), failure);
        }

        publishProgress(progressListener, 45, "正在备份平台 SQLite 并试跑升级脚本");
        Path staged = null;
        try {
            staged = Files.createTempFile(targetFile.getParent(), ".platform-upgrade-", ".jar");
            Files.copy(sourceFile, staged, StandardCopyOption.REPLACE_EXISTING);
            PlatformDatabaseUpgrade.Verification verification;
            try {
                verification = platformDatabaseUpgrade.rehearse(staged);
            } catch (IOException | SQLException | IllegalArgumentException failure) {
                throw new DeploymentExecutionException("平台数据库升级预检失败，当前 JAR 保留",
                        safeMessage(failure), failure);
            }
            String checked = "数据库升级试跑通过：" + verification.getLastScript() + "，在线备份：" + verification.getBackup();
            appendHistoryLog(history, checked);
            publishOutput(outputListener, checked);
            if (Files.isRegularFile(targetFile)) {
                Path previous = targetFile.resolveSibling(fileName + ".previous-" + history.getDeployId());
                Files.copy(targetFile, previous, StandardCopyOption.COPY_ATTRIBUTES);
            }
            Files.move(staged, targetFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | SecurityException failure) {
            throw new DeploymentExecutionException("平台 JAR 替换失败，请检查发布目录及原子替换支持",
                    buildCopyFailureDetail(failure, sourceFile, targetFile), failure);
        } finally {
            if (staged != null) {
                try {
                    Files.deleteIfExists(staged);
                } catch (IOException failure) {
                    log.warn("Unable to remove staged platform JAR {}", staged, failure);
                }
            }
        }
        platformRestartLauncher.validateRestart(command, targetFile);
        String message = "平台部署包已通过校验，等待异步启动命令";
        appendHistoryLog(history, message);
        publishProgress(progressListener, 80, message);
        publishOutput(outputListener, message);
    }

    private boolean isPlatformUpdate(DeployConfig config) {
        return config != null && PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode());
    }

    private void deployFrontendPackage(DeployHistory history,
                                       Path sourceFile,
                                       Path targetDirectory,
                                       DeployConfig config,
                                       String fileName,
                                       String workingDirectory,
                                       BiConsumer<Integer, String> progressListener,
                                       Consumer<String> outputListener, String deploymentArgs) {
        try {
            frontendDeploymentService.deploy(
                    sourceFile,
                    targetDirectory,
                    config.getFrontendPreservePaths(),
                    history.getDeployId(),
                    progressListener,
                    outputListener,
                    () -> runPostDeployCommand(
                            history,
                            config,
                            fileName,
                            sourceFile,
                            targetDirectory,
                            workingDirectory,
                            progressListener,
                            outputListener,
                            deploymentArgs,
                            false,
                            "正在执行前端发布后置命令",
                            "前端部署完成，未配置后置命令",
                            null
                    )
            );
            appendHistoryLog(history, "前端发布包已通过预发布目录切换到 " + targetDirectory);
        } catch (FrontendDeploymentException ex) {
            throw new DeploymentExecutionException(ex.getUserMessage(), ex.getDetailMessage(), ex);
        }
    }

    private void validateFrontendFileConfig(UploadedFile file, DeployConfig config) {
        if (DeployConfig.DeployType.fromCode(config.getDeployType()) != DeployConfig.DeployType.FRONTEND) {
            return;
        }
        if (file.getConfigId() == null || !config.getId().equals(file.getConfigId())) {
            throw new DeploymentExecutionException("前端发布文件与部署配置不一致，请重新上传");
        }
        try {
            if (!java.util.regex.Pattern.compile(config.getFilePattern()).matcher(file.getName()).matches()) {
                throw new DeploymentExecutionException("前端发布文件名与部署配置不匹配，请重新上传");
            }
        } catch (java.util.regex.PatternSyntaxException ex) {
            throw new DeploymentExecutionException("前端部署配置的文件匹配规则无效", safeMessage(ex), ex);
        }
    }

    private void runPostDeployCommand(DeployHistory history,
                                      DeployConfig config,
                                      String fileName,
                                      Path sourceFile,
                                      Path deployedTarget,
                                      String workingDirectory,
                                      BiConsumer<Integer, String> progressListener,
                                      Consumer<String> outputListener,
                                      String deploymentArgs,
                                      boolean currentArtifactLaunch,
                                      String progressMessage,
                                      String emptyCommandMessage,
                                      Runnable copyAfterPreflight) {
        Runnable beforeLaunch = () -> {
            if (copyAfterPreflight != null) {
                copyAfterPreflight.run();
            }
            publishProgress(progressListener, 80, progressMessage);
        };
        String command = resolveDeployCommand(config, fileName, sourceFile, deployedTarget, workingDirectory, deploymentArgs);
        if (command.isEmpty()) {
            if (currentArtifactLaunch) {
                throw new DeploymentExecutionException("服务未配置启动命令，无法启动当前资源包");
            }
            if (copyAfterPreflight != null) {
                copyAfterPreflight.run();
            }
            if (projectRuntimeService != null && DeployConfig.DeployType.fromCode(config.getDeployType()).capturesScriptRuntime()) {
                projectRuntimeService.capture(config.getId(), null);
            }
            appendHistoryLog(history, emptyCommandMessage);
            publishOutput(outputListener, emptyCommandMessage);
            return;
        }

        CommandSpec commandSpec = buildCommandSpec(projectConsoleService != null && !projectConsoleService.command(config.getId()).isEmpty() ? "BASH" : config.getCommandExecutor(), command, workingDirectory);
        Map<String, String> environment;
        boolean nativeJava = false;
        try {
            environment = new java.util.LinkedHashMap<>();
            if (projectConsoleService != null) {
                String contentType = history.getFile() == null ? null : history.getFile().getContentType();
                String dependencyMode = ReleaseArtifact.dependencyMode(contentType);
                environment.putAll(dependencyMode == null
                        ? projectConsoleService.environment(config.getId(), deployedTarget)
                        : projectConsoleService.environment(config.getId(), deployedTarget, dependencyMode));
                nativeJava = DeployConfig.DeployType.fromCode(config.getDeployType()).capturesScriptRuntime()
                        && Optional.ofNullable(projectConsoleService.profile(config.getId()))
                        .filter(profile -> "JAVA".equals(profile.getRuntime()))
                        .map(profile -> "shipyard-java-start.sh".equals(profile.getScript())).orElse(false);
            }
            environment.put("SHIPYARD_LAUNCH_MODE", currentArtifactLaunch ? "current" : "publish");
            if (currentArtifactLaunch && admission.isWorkspaceMigrationOwner()) {
                environment.put("SHIPYARD_WORKSPACE_MIGRATION", "1");
            }
            if (projectRuntimeService != null && nativeJava) {
                environment.put("SHIPYARD_JAVA_HEALTH_URL",
                        java.util.Objects.toString(projectRuntimeService.nativeJavaHealthUrl(config.getId()), ""));
            }
        }
        catch (IllegalArgumentException | IllegalStateException error) {
            String message = "准备服务运行环境失败：" + sanitizeCommandOutput(safeMessage(error));
            publishOutput(outputListener, message);
            throw new DeploymentExecutionException(message, message, error);
        }
        CommandSpec collectorSpec = null;
        if (copyAfterPreflight != null) {
            publishProgress(progressListener, 45, "正在检查 Python 发布依赖");
            String collectorCommand = resolveDeployCommand(config, fileName, sourceFile, sourceFile,
                    workingDirectory, deploymentArgs);
            // The built-in collector uses absolute paths and can run before the deploy directory exists.
            collectorSpec = buildCommandSpec("BASH", collectorCommand, null);
        }
        Runnable start = () -> {
            beforeLaunch.run();
            publishOutput(outputListener, "> " + command);
        };
        CommandExecutionResult commandResult = executeWithManagedWheels(history, commandSpec, collectorSpec,
                sourceFile, environment, outputListener, start);
        history.setLogPath(appendLog(history.getLogPath(), commandResult.getOutput()));

        if (!commandResult.isSuccess()) {
            if (projectRuntimeService != null && nativeJava && commandResult.getOutput().contains("ROLLBACK: restored previous JAR\n")) {
                projectRuntimeService.capture(config.getId(), commandResult.getOutput());
            }
            throw new DeploymentExecutionException(
                    resolveCommandFailureMessage(commandResult),
                    sanitizeCommandOutput(commandResult.getOutput()),
                    commandResult.getException()
            );
        }
        if (projectRuntimeService != null && DeployConfig.DeployType.fromCode(config.getDeployType()).capturesScriptRuntime()) {
            if (currentArtifactLaunch) {
                projectRuntimeService.captureAfterRestart(config.getId(), commandResult.getOutput());
            } else {
                projectRuntimeService.capture(config.getId(), commandResult.getOutput());
            }
        }
    }

    public String executeCommand(List<String> command, String workingDirectory) {
        return executeCommandWithResult(command, workingDirectory, null).getOutput();
    }

    public String executeCommand(String command) {
        CommandSpec commandSpec = buildCommandSpec(DeployConfig.CommandExecutor.AUTO.getCode(), command, null);
        return executeCommandWithResult(commandSpec.getCommand(), commandSpec.getWorkingDirectory(), null).getOutput();
    }

    private CommandExecutionResult executeCommandWithResult(List<String> command,
                                                            String workingDirectory,
                                                            Consumer<String> outputListener) {
        return executeCommandWithResult(command, workingDirectory, outputListener, java.util.Collections.emptyMap());
    }

    private CommandExecutionResult executeCommandWithResult(List<String> command, String workingDirectory,
            Consumer<String> outputListener, java.util.Map<String,String> environment) {
        StringBuilder result = new StringBuilder();
        int exitCode = -1;
        Exception exception = null;

        try {
            ProcessBuilder processBuilder = new ProcessBuilder(command);
            processBuilder.environment().putAll(environment);
            if (workingDirectory != null && !workingDirectory.trim().isEmpty()) {
                Path workingDirPath = resolveExistingDirectory(workingDirectory, "工作目录");
                processBuilder.directory(workingDirPath.toFile());
            }
            processBuilder.redirectErrorStream(true);

            log.info("command: {}", command);
            Process process = processBuilder.start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    result.append(line).append(LINE_SEPARATOR);
                    publishOutput(outputListener, line);
                }
            }

            exitCode = process.waitFor();
            String exitLine = "Exit Code: " + exitCode;
            result.append(exitLine).append(LINE_SEPARATOR);
            publishOutput(outputListener, exitLine);
        } catch (DeploymentExecutionException ex) {
            throw ex;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            exception = ex;
            String errorLine = "Exception executing command: " + safeMessage(ex);
            result.append(errorLine);
            publishOutput(outputListener, errorLine);
        }

        return new CommandExecutionResult(exitCode, result.toString(), exception);
    }

    private CommandExecutionResult executeWithManagedWheels(DeployHistory history, CommandSpec spec,
            CommandSpec collectorSpec, Path source, Map<String, String> environment, Consumer<String> output,
            Runnable beforeLaunch) {
        String mode = environment.get("SHIPYARD_DEPENDENCY_MODE");
        if (collectorSpec == null || mode == null || (mode.isEmpty() && dependencyRepository == null)) {
            beforeLaunch.run();
            return executeCommandWithResult(spec.getCommand(), spec.getWorkingDirectory(), output, environment);
        }
        try {
            if (imageArtifacts != null) imageArtifacts.prepareNativePython(environment.get("PYTHON_IMAGE"));
            if (!mode.isEmpty()) {
                if (dependencyRepository != null) dependencyRepository.ensureDefault();
                try (PythonDependencyRepository.Lease lease = dependencyRepository != null
                        ? dependencyRepository.acquire() : null) {
                    if (lease != null) {
                        dependencyRepository.applyInstallCache(environment);
                        if ("DELTA".equals(mode)) environment.put("SHIPYARD_DELTA_WHEEL_RESOURCES", lease.resources.toString());
                    }
                    Map<String, String> collectorEnv = new java.util.LinkedHashMap<>(environment);
                    collectorEnv.put("SHIPYARD_DEPENDENCY_PREFLIGHT_ONLY", "1");
                    collectorEnv.put("SHIPYARD_ARTIFACT", source.toString());
                    try (WheelPreflight preflight = new WheelPreflight()) {
                        collectorEnv.put("SHIPYARD_DEPENDENCY_CHECK_CONTAINER", preflight.containerName());
                        if (dependencyRepository != null) {
                            collectorEnv.put("SHIPYARD_DEPENDENCY_REPOSITORY_STAGE", preflight.directory.toString());
                        }
                        checkDependencies(history, collectorSpec, collectorEnv, preflight.containerName(), output);
                        if (dependencyRepository != null) {
                            registerBundledWheels(history, preflight.directory, output);
                        }
                    }
                    beforeLaunch.run();
                    return executeCommandWithResult(spec.getCommand(), spec.getWorkingDirectory(), output, environment);
                }
            }
            dependencyRepository.ensureDefault();
            try (PythonDependencyRepository.Lease ignored = dependencyRepository.acquire();
                 WheelPreflight preflight = new WheelPreflight()) {
                try (PythonDependencyRepository.Lease collection = dependencyRepository.acquireForWheelCollection()) {
                    dependencyRepository.applyEnvironment(environment);
                    String projectOnline = environment.get("SHIPYARD_DEPENDENCY_PROJECT_ONLINE");
                    if (projectOnline != null && !projectOnline.isEmpty()) {
                        environment.put("PYTHON_ONLINE", Boolean.toString(collection.autoPull && Boolean.parseBoolean(projectOnline)));
                    }
                    Path snapshot = preflight.directory;
                    try (java.io.InputStream input = new ClassPathResource("runtime/dependency-bundle.py").getInputStream()) {
                        Files.copy(input, snapshot.resolve("dependency-bundle.py"));
                    }
                    Map<String, String> collectorEnv = new java.util.LinkedHashMap<>(environment);
                    collectorEnv.put("SHIPYARD_ARTIFACT", source.toString());
                    collectorEnv.put("SHIPYARD_DEPENDENCY_WHEEL_STAGE", snapshot.toString());
                    collectorEnv.put("SHIPYARD_DEPENDENCY_COLLECT_ONLY", "1");
                    publishOutput(output, "检查共享仓库并准备当前发布所需的 Wheel");
                    checkDependencies(history, collectorSpec, collectorEnv, preflight.containerName(), output);
                    if (dependencyRepository.registerSnapshot(snapshot.resolve("install"))) {
                        environment.put("SHIPYARD_DEPENDENCY_WHEEL_STAGE", snapshot.toString());
                        environment.put("SHIPYARD_DEPENDENCY_COLLECT_ONLY", "0");
                    }
                }
                beforeLaunch.run();
                return executeCommandWithResult(spec.getCommand(), spec.getWorkingDirectory(), output, environment);
            }
        } catch (IOException | IllegalArgumentException | IllegalStateException error) {
            String message = "准备发布 Wheel 失败：" + sanitizeCommandOutput(safeMessage(error));
            publishOutput(output, message);
            throw new DeploymentExecutionException(message, message, error);
        }
    }

    private void registerBundledWheels(DeployHistory history, Path snapshot, Consumer<String> output) throws IOException {
        Path wheels = snapshot.resolve("repository-wheels");
        if (!Files.isDirectory(wheels, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("版本包依赖检查未生成共享仓库收录目录");
        }
        dependencyRepository.ensureDefault();
        try (PythonDependencyRepository.Lease ignored = dependencyRepository.acquireForWheelCollection()) {
            List<String> conflicts = dependencyRepository.ingestForExport(wheels, Collections.emptySet());
            for (String conflict : conflicts) {
                String message = "共享仓库已有同名异摘要 Wheel，已保留现有文件：" + conflict;
                appendHistoryLog(history, message);
                publishOutput(output, message);
            }
        }
    }

    private void checkDependencies(DeployHistory history, CommandSpec spec, Map<String, String> environment,
                                   String container, Consumer<String> output) {
        Path directory = spec.getWorkingDirectory() == null || spec.getWorkingDirectory().isEmpty()
                ? null : Paths.get(spec.getWorkingDirectory());
        RuntimeCommandRunner.Result result;
        try {
            result = runtimeCommandRunner.run(spec.getCommand(), directory, 900, environment);
        } catch (IllegalStateException error) {
            try {
                runtimeCommandRunner.run(java.util.Arrays.asList("docker", "rm", "-f", container), null, 15);
            } catch (IllegalStateException cleanupError) {
                error.addSuppressed(cleanupError);
            }
            throw error;
        }
        String log = result.getOutput()
                .replaceAll("(?i)(https?://)[^\\s/@]+@", "$1[REDACTED]@")
                .replaceAll("(?i)([?&][^=\\s&]+)=([^\\s&]+)", "$1=[REDACTED]");
        history.setLogPath(appendLog(history.getLogPath(), log));
        for (String line : log.split("\\r?\\n")) {
            publishOutput(output, line);
        }
        if (result.getExitCode() != 0) {
            String missing = missingWheelMessage(log);
            String detail = dependencyResolutionFailure(log);
            if (detail.isEmpty()) {
                detail = sanitizeCommandOutput(log);
            }
            if (detail.isEmpty()) {
                detail = "检查进程退出，退出码 " + result.getExitCode();
            }
            throw new DeploymentExecutionException(missing.isEmpty() ? "Python 发布依赖检查失败：" + detail : missing,
                    missing.isEmpty() ? detail : missing, null);
        }
    }

    private final class WheelPreflight implements AutoCloseable {
        private final Path directory = projectResourceStorage.staging();

        private WheelPreflight() throws IOException {
        }

        private String containerName() {
            return "shipyard-wheels-" + directory.getFileName();
        }

        /** 清理本次发布的依赖暂存目录。 */
        @Override
        public void close() {
            cleanWheelSnapshot(directory);
        }
    }

    private String dependencyResolutionFailure(String log) {
        String prefix = "DEPENDENCY_RESOLUTION_FAILED: ";
        for (String line : log.split("\\r?\\n")) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).trim();
            }
        }
        return "";
    }

    private String missingWheelMessage(String output) {
        String onlineRetry = "WHEEL_COLLECTION: resolving missing packages online";
        int retry = output.lastIndexOf(onlineRetry);
        String finalCheck = retry < 0 ? output : output.substring(retry + onlineRetry.length());
        String prefix = "WHEEL_MISSING: ";
        java.util.Set<String> missing = new java.util.LinkedHashSet<>();
        for (String line : finalCheck.split("\\r?\\n")) {
            if (!line.startsWith(prefix)) {
                continue;
            }
            String pin = line.substring(prefix.length()).trim();
            if (pin.matches("[A-Za-z0-9][A-Za-z0-9._+!=<>~,-]{0,199}")) {
                missing.add(pin);
            }
        }
        if (missing.isEmpty()) {
            return "";
        }
        String list = missing.stream().limit(8).collect(java.util.stream.Collectors.joining("、"));
        return "Python 发布依赖不足，已停止发布。缺少：" + list
                + (missing.size() > 8 ? " 等 " + missing.size() + " 项，完整清单见日志" : "");
    }

    private void cleanWheelSnapshot(Path snapshot) {
        if (!snapshot.getFileName().toString().startsWith("import-") || Files.isSymbolicLink(snapshot)) return;
        try (java.util.stream.Stream<Path> files = Files.walk(snapshot)) {
            for (Path file : (Iterable<Path>) files.sorted(java.util.Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(file);
            }
        } catch (IOException | IllegalArgumentException error) {
            log.warn("无法清理发布 Wheel 暂存目录 {}", snapshot, error);
        }
    }

    private CommandSpec buildCommandSpec(String executorCode, String command, String workingDirectory) {
        if (command == null || command.trim().isEmpty()) {
            throw new DeploymentExecutionException("发布命令不能为空");
        }

        DeployConfig.CommandExecutor executor = DeployConfig.CommandExecutor.fromCode(executorCode);
        List<String> commandList = new ArrayList<>();
        switch (executor) {
            case CMD:
                commandList.add("cmd.exe");
                commandList.add("/c");
                commandList.add(command);
                break;
            case POWERSHELL:
                commandList.add(WINDOWS ? "powershell.exe" : "pwsh");
                commandList.add("-ExecutionPolicy");
                commandList.add("Bypass");
                commandList.add("-Command");
                commandList.add(command);
                break;
            case BASH:
                commandList.add(WINDOWS ? "bash" : "/bin/bash");
                commandList.add("-lc");
                commandList.add(command);
                break;
            case DIRECT:
                commandList.addAll(parseDirectCommand(command));
                break;
            case AUTO:
            default:
                if (WINDOWS) {
                    commandList.add("cmd.exe");
                    commandList.add("/c");
                } else {
                    commandList.add("/bin/sh");
                    commandList.add("-c");
                }
                commandList.add(command);
                break;
        }

        return new CommandSpec(commandList, workingDirectory);
    }

    private List<String> parseDirectCommand(String command) {
        List<String> arguments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        char quoteChar = 0;

        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (inQuote) {
                if (ch == quoteChar) {
                    inQuote = false;
                } else if (ch == '\\' && i + 1 < command.length() && command.charAt(i + 1) == quoteChar) {
                    current.append(quoteChar);
                    i++;
                } else {
                    current.append(ch);
                }
                continue;
            }

            if (Character.isWhitespace(ch)) {
                if (current.length() > 0) {
                    arguments.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }

            if (ch == '"' || ch == '\'') {
                inQuote = true;
                quoteChar = ch;
                continue;
            }

            current.append(ch);
        }

        if (inQuote) {
            throw new DeploymentExecutionException("直接执行模式下命令引号未闭合，请检查命令内容");
        }
        if (current.length() > 0) {
            arguments.add(current.toString());
        }
        if (arguments.isEmpty()) {
            throw new DeploymentExecutionException("发布命令不能为空");
        }
        return arguments;
    }

    private String resolveDeployCommand(DeployConfig config,
                                        String fileName,
                                        Path sourceFile,
                                        Path deployedTarget,
                                        String workingDirectory, String deploymentArgs) {
        String template = config.getCommand() == null ? "" : config.getCommand().trim();
        String managedScript = projectConsoleService == null ? "" : projectConsoleService.command(config.getId());
        if (!managedScript.isEmpty()) { template = managedScript + " " + DeploymentCommandArguments.PLACEHOLDER; }
        if (template.isEmpty()) {
            return "";
        }

        String deployPath = Files.isDirectory(deployedTarget)
                ? deployedTarget.toString()
                : (deployedTarget.getParent() == null ? deployedTarget.toString() : deployedTarget.getParent().toString());

        String resolved = template
                .replace(DeploymentCommandArguments.PLACEHOLDER, deploymentArgs == null ? "" : deploymentArgs)
                .replace("{filename}", fileName)
                .replace("{filePath}", deployedTarget.toString())
                .replace("{deployFilePath}", deployedTarget.toString())
                .replace("{sourceFilePath}", sourceFile.toString())
                .replace("{uploadedFilePath}", sourceFile.toString())
                .replace("{deployPath}", deployPath)
                .replace("{workingDirectory}", workingDirectory == null ? "" : workingDirectory)
                .trim();

        return normalizeJavaJarCommand(resolved, deployedTarget, fileName);
    }

    private String normalizeJavaJarCommand(String resolvedCommand, Path deployedTarget, String fileName) {
        if (resolvedCommand == null || resolvedCommand.isEmpty()) {
            return "";
        }

        String lowerCommand = resolvedCommand.toLowerCase(Locale.ROOT);
        if (!lowerCommand.contains(JAVA_LAUNCH_PREFIX)) {
            return resolvedCommand;
        }

        String normalized = wrapJarArgumentIfNeeded(resolvedCommand, deployedTarget.toString());
        if (!normalized.equals(resolvedCommand)) {
            return normalized;
        }

        return wrapJarArgumentIfNeeded(resolvedCommand, fileName);
    }

    private String wrapJarArgumentIfNeeded(String command, String jarArgument) {
        if (jarArgument == null || jarArgument.trim().isEmpty()) {
            return command;
        }
        if (!containsWhitespace(jarArgument)) {
            return command;
        }

        String rawPattern = "-jar " + jarArgument;
        String doubleQuotedPattern = "-jar \"" + jarArgument + "\"";
        String singleQuotedPattern = "-jar '" + jarArgument + "'";
        if (command.contains(doubleQuotedPattern) || command.contains(singleQuotedPattern) || !command.contains(rawPattern)) {
            return command;
        }
        return command.replace(rawPattern, doubleQuotedPattern);
    }

    private boolean containsWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private void createDirectories(Path targetDirectory) {
        try {
            Files.createDirectories(targetDirectory);
        } catch (IOException ex) {
            throw new DeploymentExecutionException(
                    "发布路径不可用，请检查目录配置和写入权限",
                    "directory=" + targetDirectory + ", error=" + safeMessage(ex),
                    ex
            );
        }
    }

    private String resolveWorkingDirectory(DeployConfig config, Path targetDirectory) {
        String workingDirectory = config.getWorkingDirectory();
        if (workingDirectory == null || workingDirectory.trim().isEmpty()) {
            return null;
        }
        return workingDirectory.trim();
    }

    private Path resolveExistingPath(String value, String fieldName) {
        Path path = resolvePath(value, fieldName);
        if (!Files.exists(path)) {
            throw new DeploymentExecutionException(fieldName + "不存在，请检查文件是否仍可访问", path.toString());
        }
        return path;
    }

    private Path resolveDirectoryPath(String value, String fieldName) {
        Path path = resolvePath(value, fieldName);
        if (Files.exists(path) && !Files.isDirectory(path)) {
            throw new DeploymentExecutionException(fieldName + "不是目录，请检查配置", path.toString());
        }
        return path;
    }

    private Path resolveExistingDirectory(String value, String fieldName) {
        Path path = resolvePath(value, fieldName);
        if (!Files.exists(path)) {
            throw new DeploymentExecutionException(fieldName + "不存在，请检查配置", path.toString());
        }
        if (!Files.isDirectory(path)) {
            throw new DeploymentExecutionException(fieldName + "不是目录，请检查配置", path.toString());
        }
        return path;
    }

    private Path resolvePath(String value, String fieldName) {
        if (value == null || value.trim().isEmpty()) {
            throw new DeploymentExecutionException(fieldName + "不能为空");
        }
        try {
            return Paths.get(value.trim()).toAbsolutePath().normalize();
        } catch (InvalidPathException ex) {
            throw new DeploymentExecutionException(fieldName + "格式不正确，请检查命令配置", safeMessage(ex), ex);
        }
    }

    private String buildCopyFailureDetail(Exception ex, Path sourceFile, Path targetFile) {
        return "source=" + sourceFile + ", target=" + targetFile + ", error=" + safeMessage(ex);
    }

    private String resolveCommandFailureMessage(CommandExecutionResult result) {
        if (result.getException() != null) {
            if (isCommandNotFound(result.getException())) {
                return "未找到命令执行器或启动程序，请检查执行方式和命令内容";
            }
            if (result.getException() instanceof InterruptedException) {
                return "发布命令执行被中断，请稍后重试";
            }
            return "发布命令启动失败，请检查工作目录、执行方式和命令配置";
        }

        String missing = missingWheelMessage(result.getOutput());
        if (!missing.isEmpty()) {
            return missing;
        }
        String sanitizedOutput = sanitizeCommandOutput(result.getOutput());
        if (sanitizedOutput.isEmpty()) {
            return "发布命令执行失败，请检查启动命令或运行环境";
        }
        return "发布命令执行失败，退出码 " + result.getExitCode() + "：" + sanitizedOutput;
    }

    private boolean isCommandNotFound(Exception exception) {
        String message = safeMessage(exception).toLowerCase(Locale.ROOT);
        return message.contains("createprocess error=2")
                || message.contains("cannot run program")
                || message.contains("no such file or directory")
                || message.contains("系统找不到指定的文件");
    }

    private void publishProgress(BiConsumer<Integer, String> progressListener, int progress, String message) {
        if (progressListener != null) {
            progressListener.accept(progress, message);
        }
    }

    private void publishOutput(Consumer<String> outputListener, String message) {
        if (outputListener != null && message != null) {
            outputListener.accept(message);
        }
    }

    private void appendHistoryLog(DeployHistory history, String message) {
        history.setLogPath(appendLog(history.getLogPath(), message));
    }

    private String appendFailureMessage(String currentLog, String message) {
        return appendLog(currentLog, message == null || message.isEmpty() ? "发布失败，未返回额外错误信息" : message);
    }

    private String appendLog(String currentLog, String message) {
        if (message == null || message.isEmpty()) {
            return currentLog;
        }

        StringBuilder builder = new StringBuilder();
        if (currentLog != null && !currentLog.isEmpty()) {
            builder.append(currentLog);
            if (!currentLog.endsWith(LINE_SEPARATOR)) {
                builder.append(LINE_SEPARATOR);
            }
        }
        builder.append(message);
        return builder.toString();
    }

    private String formatDateTime(LocalDateTime dateTime) {
        return dateTime == null ? "" : DISPLAY_TIME_FORMATTER.format(dateTime);
    }

    private String resolveStatusText(String status) {
        if (DeployHistory.DeployStatus.SUCCESS.name().equals(status)) {
            return "发布成功";
        }
        if (DeployHistory.DeployStatus.FAILED.name().equals(status)) {
            return "发布失败";
        }
        if (DeployHistory.DeployStatus.IN_PROGRESS.name().equals(status)) {
            return "发布中";
        }
        return "等待中";
    }

    private String resolveReasonText(DeployHistory history) {
        if (history.getErrorMessage() != null && !history.getErrorMessage().isEmpty()) {
            return history.getErrorMessage();
        }
        if (DeployHistory.DeployStatus.SUCCESS.name().equals(history.getStatus())) {
            return "发布完成";
        }
        String log = sanitizeCommandOutput(history.getLogPath());
        return log.isEmpty() ? "暂无错误详情" : log;
    }

    private String sanitizeCommandOutput(String output) {
        if (output == null || output.trim().isEmpty()) {
            return "";
        }

        String[] lines = output.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("Exit Code:")) {
                continue;
            }
            return line.length() > 180 ? line.substring(0, 180) + "..." : line;
        }
        return output.length() > 180 ? output.substring(0, 180) + "..." : output;
    }

    private String safeMessage(Throwable throwable) {
        if (throwable == null) {
            return "未知错误";
        }
        if (throwable.getMessage() != null && !throwable.getMessage().trim().isEmpty()) {
            return throwable.getMessage();
        }
        return throwable.getClass().getSimpleName();
    }

    private static class CommandExecutionResult {
        private final int exitCode;
        private final String output;
        private final Exception exception;

        private CommandExecutionResult(int exitCode, String output, Exception exception) {
            this.exitCode = exitCode;
            this.output = output;
            this.exception = exception;
        }

        private boolean isSuccess() {
            return exitCode == 0 && exception == null;
        }

        private int getExitCode() {
            return exitCode;
        }

        private String getOutput() {
            return output;
        }

        private Exception getException() {
            return exception;
        }
    }

    private static class CommandSpec {
        private final List<String> command;
        private final String workingDirectory;

        private CommandSpec(List<String> command, String workingDirectory) {
            this.command = command;
            this.workingDirectory = workingDirectory;
        }

        private List<String> getCommand() {
            return command;
        }

        private String getWorkingDirectory() {
            return workingDirectory;
        }
    }

    public static class DeploymentExecutionException extends RuntimeException {
        private final String userMessage;
        private final String detailMessage;
        private Long deploymentId;

        /**
         * 获取失败发布已落库的历史主键。
         * @return 历史主键，校验阶段失败时为空
         */
        public Long getDeploymentId() { return deploymentId; }

        /**
         * 关联失败部署历史，供任务日志在重启后恢复。
         * @param deploymentId 历史主键
         */
        public void setDeploymentId(Long deploymentId) { this.deploymentId = deploymentId; }

        public DeploymentExecutionException(String userMessage) {
            super(userMessage);
            this.userMessage = userMessage;
            this.detailMessage = userMessage;
        }

        public DeploymentExecutionException(String userMessage, String detailMessage) {
            super(userMessage);
            this.userMessage = userMessage;
            this.detailMessage = detailMessage == null || detailMessage.isEmpty() ? userMessage : detailMessage;
        }

        public DeploymentExecutionException(String userMessage, String detailMessage, Throwable cause) {
            super(userMessage, cause);
            this.userMessage = userMessage;
            this.detailMessage = detailMessage == null || detailMessage.isEmpty() ? userMessage : detailMessage;
        }

        public String getUserMessage() {
            return userMessage;
        }

        public String getDetailMessage() {
            return detailMessage;
        }
    }
}
