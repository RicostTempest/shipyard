package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.entity.DeployConfig;
import org.springframework.stereotype.Service;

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

    /**
     * 创建平台更新设置服务。
     *
     * @param configService 通用部署配置服务
     */
    public PlatformUpdateSettingsService(DeployConfigService configService) {
        this.configService = configService;
    }

    /**
     * 读取当前平台更新设置，尚未保存时返回可编辑的默认值。
     *
     * @return 平台更新三字段设置
     */
    public PlatformUpdateSettings getSettings() {
        Optional<DeployConfig> configured = configService.getConfigByCode(CONFIG_CODE);
        if (!configured.isPresent()) {
            return new PlatformUpdateSettings(DEFAULT_ARTIFACT_NAME, "", "");
        }
        DeployConfig config = configured.get();
        return new PlatformUpdateSettings(
                extractArtifactName(config.getFilePattern()),
                valueOrEmpty(config.getDeployPath()),
                valueOrEmpty(config.getCommand())
        );
    }

    /**
     * 保存平台更新设置并自动维护固定的内部部署配置。
     *
     * @param settings 用户提交的平台更新设置
     * @return 已规范化并保存的平台更新设置
     * @throws IllegalArgumentException 文件名或路径格式无效时抛出
     */
    public PlatformUpdateSettings saveSettings(PlatformUpdateSettings settings) {
        PlatformUpdateSettings normalized = normalizeAndValidate(settings);
        DeployConfig config = configService.getConfigByCode(CONFIG_CODE).orElseGet(DeployConfig::new);
        config.setCode(CONFIG_CODE);
        config.setName(CONFIG_NAME);
        config.setDeployType(DeployConfig.DeployType.BACKEND.getCode());
        config.setFilePattern("^" + Pattern.quote(normalized.getArtifactName()) + "$");
        config.setDeployPath(normalized.getUploadDirectory());
        config.setCommand(normalized.getStartupScript());
        config.setCommandExecutor(DeployConfig.CommandExecutor.DIRECT.getCode());
        Path scriptPath = Paths.get(normalized.getStartupScript());
        config.setWorkingDirectory(scriptPath.getParent() == null ? "" : scriptPath.getParent().toString());
        config.setFrontendPreservePaths(Collections.singletonList("config.js"));
        configService.saveConfig(config);
        return normalized;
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
        String startupScript = trim(settings.getStartupScript());
        if (artifactName.isEmpty() || uploadDirectory.isEmpty() || startupScript.isEmpty()) {
            throw new IllegalArgumentException("平台包名称、上传位置和启动脚本均不能为空");
        }
        if (artifactName.contains(UNIX_SEPARATOR) || artifactName.contains(WINDOWS_SEPARATOR) || !artifactName.toLowerCase().endsWith(JAR_SUFFIX)) {
            throw new IllegalArgumentException("平台包名称必须是不含路径的 JAR 文件名");
        }
        validateAbsolutePath(uploadDirectory, "上传位置");
        validateAbsolutePath(startupScript, "启动脚本");
        return new PlatformUpdateSettings(artifactName, uploadDirectory, startupScript);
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
