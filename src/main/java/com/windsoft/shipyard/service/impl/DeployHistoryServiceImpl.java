package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.windsoft.base.core.response.PageQuery;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.service.DeploymentCommandArguments;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.PlatformRestartLauncher;
import com.windsoft.shipyard.service.PlatformUpdateSettingsService;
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
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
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
    private static final String BACKEND_TYPE = "BACKEND";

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

    @org.springframework.beans.factory.annotation.Autowired
    private com.windsoft.shipyard.service.ProjectRuntimeService projectRuntimeService;

    /**
     * 创建部署历史与执行服务。
     *
     * @param fileMapper 上传文件数据访问接口
     * @param configMapper 部署配置数据访问接口
     * @param frontendDeploymentService 前端预发布与回滚服务
     * @param deploymentRecordPersistenceService 部署结果短事务持久化服务
     * @param platformRestartLauncher 平台自身更新异步启动器
     */
    public DeployHistoryServiceImpl(UploadedFileMapper fileMapper,
                                    DeployConfigMapper configMapper,
                                    FrontendDeploymentService frontendDeploymentService,
                                    DeploymentRecordPersistenceService deploymentRecordPersistenceService,
                                    PlatformRestartLauncher platformRestartLauncher) {
        this.fileMapper = fileMapper;
        this.configMapper = configMapper;
        this.frontendDeploymentService = frontendDeploymentService;
        this.deploymentRecordPersistenceService = deploymentRecordPersistenceService;
        this.platformRestartLauncher = platformRestartLauncher;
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
        publishProgress(progressListener, 10, "正在校验发布参数");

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
        DeploymentCommandArguments.validate(config, deploymentArgs);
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
            simulateDeployment(history, progressListener, outputListener, deploymentArgs);

            publishProgress(progressListener, 90, "正在保存发布记录");
            history.setDeployTime(LocalDateTime.now());
            history.setStatus(DeployHistory.DeployStatus.SUCCESS.name());
            history.setErrorMessage("发布完成");
            file.setStatus(UploadedFile.FileStatus.DEPLOYED.getValue());
            if (isPlatformUpdate(config)) {
                appendHistoryLog(history, "平台启动脚本将在发布响应完成后异步执行");
            }
            deploymentRecordPersistenceService.saveSuccess(history, file);

            if (isPlatformUpdate(config)) {
                Path deployedJar = Paths.get(config.getDeployPath()).resolve(file.getName()).toAbsolutePath().normalize();
                platformRestartLauncher.scheduleRestart(Paths.get(config.getCommand()), deployedJar);
                publishOutput(outputListener, "平台启动脚本已安排，将自动重启并恢复连接");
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
            throw new DeploymentExecutionException(history.getErrorMessage(), detail, ex);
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
                                    Consumer<String> outputListener, String deploymentArgs) {
        DeployConfig config = history.getConfig();
        UploadedFile file = history.getFile();
        DeployConfig.DeployType deployType = DeployConfig.DeployType.fromCode(config.getDeployType());

        Path sourceFile = resolveExistingPath(file.getPath(), "上传文件");
        Path targetDirectory = resolveDirectoryPath(config.getDeployPath(), "发布路径");

        String workingDirectory = resolveWorkingDirectory(config, targetDirectory);
        if (deployType == DeployConfig.DeployType.FRONTEND) {
            deployFrontendPackage(history, sourceFile, targetDirectory, config, file.getName(), workingDirectory, progressListener, outputListener, deploymentArgs);
            return;
        }

        createDirectories(targetDirectory);
        deployBackendPackage(history, sourceFile, targetDirectory, config, file.getName(), workingDirectory, progressListener, outputListener, deploymentArgs);
    }

    private void deployBackendPackage(DeployHistory history,
                                      Path sourceFile,
                                      Path targetDirectory,
                                      DeployConfig config,
                                      String fileName,
                                      String workingDirectory,
                                      BiConsumer<Integer, String> progressListener,
                                      Consumer<String> outputListener, String deploymentArgs) {
        Path targetFile = targetDirectory.resolve(fileName);

        publishProgress(progressListener, 45, "正在复制后端部署包");
        try {
            Files.copy(sourceFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | SecurityException ex) {
            throw new DeploymentExecutionException(
                    "后端部署包复制失败，请检查发布路径是否可写",
                    buildCopyFailureDetail(ex, sourceFile, targetFile),
                    ex
            );
        }

        if (isPlatformUpdate(config)) {
            try {
                platformRestartLauncher.validateRestart(Paths.get(config.getCommand()), targetFile);
            } catch (IllegalArgumentException ex) {
                throw new DeploymentExecutionException(
                        "平台启动脚本无效，请在右上角设置中检查路径",
                        safeMessage(ex),
                        ex
                );
            }
            String message = "平台部署包已复制，等待异步执行启动脚本";
            appendHistoryLog(history, message);
            publishProgress(progressListener, 80, message);
            publishOutput(outputListener, message);
            return;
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
                "正在执行后端启动命令",
                "后端部署包已复制，未配置启动命令"
        );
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
                            "正在执行前端发布后置命令",
                            "前端部署完成，未配置后置命令"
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
                                      String progressMessage,
                                      String emptyCommandMessage) {
        String command = resolveDeployCommand(config, fileName, sourceFile, deployedTarget, workingDirectory, deploymentArgs);
        if (command.isEmpty()) {
            if (projectRuntimeService != null && BACKEND_TYPE.equals(config.getDeployType())) {
                projectRuntimeService.capture(config.getId(), null);
            }
            appendHistoryLog(history, emptyCommandMessage);
            publishOutput(outputListener, emptyCommandMessage);
            return;
        }

        publishProgress(progressListener, 80, progressMessage);
        CommandSpec commandSpec = buildCommandSpec(config.getCommandExecutor(), command, workingDirectory);
        publishOutput(outputListener, "> " + command);
        CommandExecutionResult commandResult = executeCommandWithResult(commandSpec.getCommand(), commandSpec.getWorkingDirectory(), outputListener);
        history.setLogPath(appendLog(history.getLogPath(), commandResult.getOutput()));

        if (!commandResult.isSuccess()) {
            throw new DeploymentExecutionException(
                    resolveCommandFailureMessage(commandResult),
                    sanitizeCommandOutput(commandResult.getOutput()),
                    commandResult.getException()
            );
        }
        if (projectRuntimeService != null && BACKEND_TYPE.equals(config.getDeployType())) {
            projectRuntimeService.capture(config.getId(), commandResult.getOutput());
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
        StringBuilder result = new StringBuilder();
        int exitCode = -1;
        Exception exception = null;

        try {
            ProcessBuilder processBuilder = new ProcessBuilder(command);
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
            throw new DeploymentExecutionException(fieldName + "格式不正确，请检查路径配置", safeMessage(ex), ex);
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
