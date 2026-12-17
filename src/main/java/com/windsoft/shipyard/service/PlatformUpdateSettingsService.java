package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.entity.DeployConfig;
import org.springframework.stereotype.Service;
import org.springframework.boot.system.ApplicationHome;
import org.springframework.core.env.Environment;
import com.windsoft.shipyard.ShipyardApplication;
import javax.annotation.PostConstruct;
import java.nio.file.Files;
import java.util.List;
import java.util.ArrayList;
import java.io.File;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2026-08-13
 * @description 平台自身更新设置的读取、校验与内部部署配置维护服务
 */
@Service
public class PlatformUpdateSettingsService {

    private static final String JAR_SUFFIX = ".jar";
    private static final String UNIX_SEPARATOR = "/";
    private static final String WINDOWS_SEPARATOR = "\\";
    private static final String QUOTED_PATTERN_PREFIX = "^\\Q";
    private static final String QUOTED_PATTERN_SUFFIX = "\\E$";

    public static final String CONFIG_CODE = "quick-deploy-platform";
    private static final String CONFIG_NAME = "平台自身更新";
    private static final String DEFAULT_ARTIFACT_NAME = "shipyard-server.jar";

    private final DeployConfigService configService;
    private final ConsoleRelationalStore store;
    private final Environment environment;
    private PlatformUpdateSettings startupDefaults;
    private final ManagedPlatformLaunch managed;

    /**
     * 创建平台更新设置服务。
     *
     * @param configService 通用部署配置服务
     * @param store 配置持久化存储
     * @param environment 显式启动脚本覆盖配置
     */
    public PlatformUpdateSettingsService(DeployConfigService configService, ConsoleRelationalStore store,
            Environment environment) {
        this.configService = configService;
        this.store = store;
        this.environment = environment;
        this.managed = ManagedPlatformLaunch.from(environment);
    }

    /** 只在首次启动记录识别结果；后续启动不覆盖初始值和已保存的人工配置。 */
    @PostConstruct
    public synchronized void initializeDefaults() {
        startupDefaults = store.loadPlatformDefaults();
        if (managed != null) {
            PlatformUpdateSettings effective = managed.settings();
            Optional<DeployConfig> existing = configService.getConfigByCode(CONFIG_CODE);
            if (!existing.isPresent() || !managed.matches(existing.get())) persist(effective);
        }
        if (startupDefaults != null) return;
        File source = new ApplicationHome(ShipyardApplication.class).getSource();
        Path directory = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        String artifact = DEFAULT_ARTIFACT_NAME;
        if (source != null && source.isFile() && source.getName().endsWith(JAR_SUFFIX)) {
            artifact = source.getName();
            directory = source.toPath().toAbsolutePath().normalize().getParent();
        }
        String explicit = trim(environment.getProperty("app.platform-update.startup-script",
                environment.getProperty("SHIPYARD_STARTUP_SCRIPT", "")));
        List<Path> candidates = new ArrayList<>();
        String base = artifact.substring(0, artifact.length() - 4);
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        for (String name : windows ? new String[]{base + ".cmd", "start-shipyard.cmd", "start.cmd", "start.ps1"}
                : new String[]{base + ".sh", "start-shipyard.sh", "start.sh", "startup.sh"}) {
            Path candidate = directory.resolve(name);
            if (Files.isRegularFile(candidate) && !Files.isSymbolicLink(candidate)) candidates.add(candidate);
        }
        String command = trim(environment.getProperty("app.platform-update.startup-command",
                environment.getProperty("SHIPYARD_STARTUP_COMMAND", "")));
        if (command.isEmpty()) {
            String script = explicit.isEmpty() ? (candidates.size() == 1 ? candidates.get(0).toString() : "")
                    : Paths.get(explicit).toAbsolutePath().normalize().toString();
            if (!script.isEmpty()) command = PlatformStartupCommand.fromLegacyScript(script, artifact, directory.toString());
        }
        if (!command.isEmpty()) PlatformStartupCommand.validate(command);
        startupDefaults = new PlatformUpdateSettings(artifact, directory.toString(), command);
        store.savePlatformDefaults(startupDefaults);
    }

    /** 查询首次启动快照，无法确定启动命令时保持为空，交由用户明确指定。
     * @return 可追溯的初始配置，不覆盖用户修改
     */
    public PlatformUpdateSettings getStartupDefaults() {
        return new PlatformUpdateSettings(startupDefaults.getArtifactName(), startupDefaults.getUploadDirectory(), startupDefaults.getStartupCommand());
    }

    /**
     * 读取当前平台更新设置，尚未保存时返回可编辑的默认值。
     *
     * @return 平台更新设置及当前运行信息
     */
    public PlatformUpdateSettings getSettings() {
        if (managed != null) return managed.settings();
        Optional<DeployConfig> configured = configService.getConfigByCode(CONFIG_CODE);
        if (!configured.isPresent()) {
            return withDirectRuntime(getStartupDefaults());
        }
        DeployConfig config = configured.get();
        return withDirectRuntime(new PlatformUpdateSettings(
                extractArtifactName(config.getFilePattern()),
                valueOrEmpty(config.getDeployPath()),
                PlatformStartupCommand.resolve(config, extractArtifactName(config.getFilePattern()))
        ));
    }

    /**
     * 保存平台更新设置并自动维护固定的内部部署配置。
     *
     * @param settings 用户提交的平台更新设置
     * @return 已规范化并保存的平台更新设置
     * @throws IllegalArgumentException 更新配置或目标启动参数无效
     */
    public PlatformUpdateSettings saveSettings(PlatformUpdateSettings settings) {
        if (managed != null) return managed.save(settings);
        PlatformUpdateSettings normalized = normalizeAndValidate(settings);
        persist(normalized);
        return withDirectRuntime(normalized);
    }

    private PlatformUpdateSettings withDirectRuntime(PlatformUpdateSettings settings) {
        int port = environment.getProperty("local.server.port", Integer.class,
                environment.getProperty("server.port", Integer.class, 8210));
        settings.setCurrentWorkDirectory(Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize().toString());
        settings.setCurrentMode("direct");
        settings.setCurrentAccessPort(port);
        settings.setCurrentServicePort(port);
        return settings;
    }

    private void persist(PlatformUpdateSettings normalized) {
        DeployConfig config = configService.getConfigByCode(CONFIG_CODE).orElseGet(DeployConfig::new);
        config.setCode(CONFIG_CODE);
        config.setName(CONFIG_NAME);
        config.setDeployType(DeployConfig.DeployType.BACKEND.getCode());
        config.setFilePattern("^" + Pattern.quote(normalized.getArtifactName()) + "$");
        config.setDeployPath(normalized.getUploadDirectory());
        config.setCommand(normalized.getStartupCommand());
        config.setCommandExecutor(DeployConfig.CommandExecutor.AUTO.getCode());
        config.setWorkingDirectory(normalized.getUploadDirectory());
        config.setFrontendPreservePaths(Collections.singletonList("config.js"));
        configService.saveConfig(config);
    }

    /**
     * 判断文件是否为当前配置的平台更新包。
     *
     * @param fileName 待判断的上传文件名
     * @return 文件名与平台包名称完全一致时返回 true
     */
    public boolean isPlatformArtifact(String fileName) {
        return fileName != null && fileName.equalsIgnoreCase(getSettings().getArtifactName());
    }

    private PlatformUpdateSettings normalizeAndValidate(PlatformUpdateSettings settings) {
        if (settings == null) {
            throw new IllegalArgumentException("平台更新设置不能为空");
        }
        String artifactName = trim(settings.getArtifactName());
        String uploadDirectory = trim(settings.getUploadDirectory());
        String startupCommand = trim(settings.getStartupCommand());
        if (artifactName.isEmpty() || uploadDirectory.isEmpty() || startupCommand.isEmpty()) {
            throw new IllegalArgumentException("平台包名称、上传目录和启动命令均不能为空");
        }
        if (artifactName.contains(UNIX_SEPARATOR) || artifactName.contains(WINDOWS_SEPARATOR) || !artifactName.toLowerCase().endsWith(JAR_SUFFIX)) {
            throw new IllegalArgumentException("平台包名称必须是不含路径的 JAR 文件名");
        }
        if ((artifactName + uploadDirectory + startupCommand).indexOf('\0') >= 0
                || (artifactName + uploadDirectory + startupCommand).indexOf('\n') >= 0
                || (artifactName + uploadDirectory + startupCommand).indexOf('\r') >= 0)
            throw new IllegalArgumentException("更新配置不能包含换行或控制字符");
        validateAbsolutePath(uploadDirectory, "上传目录");
        PlatformStartupCommand.validate(startupCommand);
        return new PlatformUpdateSettings(artifactName, uploadDirectory, startupCommand);
    }

    private void validateAbsolutePath(String value, String fieldName) {
        try {
            if (!Paths.get(value).isAbsolute()) {
                throw new IllegalArgumentException(fieldName + "必须填写绝对路径");
            }
        } catch (InvalidPathException ex) {
            throw new IllegalArgumentException(fieldName + "不是有效路径", ex);
        }
    }

    private String extractArtifactName(String filePattern) {
        if (filePattern != null && filePattern.startsWith(QUOTED_PATTERN_PREFIX) && filePattern.endsWith(QUOTED_PATTERN_SUFFIX)) {
            return filePattern.substring(3, filePattern.length() - 3).replace("\\E\\\\E\\Q", "\\E");
        }
        return DEFAULT_ARTIFACT_NAME;
    }

    private String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }
}
