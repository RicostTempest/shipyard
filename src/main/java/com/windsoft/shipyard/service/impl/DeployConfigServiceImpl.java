package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.frontend.FrontendArchiveValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static com.windsoft.shipyard.entity.DeployConfig.DeployType.BACKEND;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署配置维护、业务校验与文件匹配实现
 */
@Service
public class DeployConfigServiceImpl extends ServiceImpl<DeployConfigMapper, DeployConfig> implements DeployConfigService {

    private static final String NUMERIC_REFERENCE_PATTERN = "\\d+";
    private static final String CONFIG_CODE_PATTERN = "(?!\\d+$)[A-Za-z0-9][A-Za-z0-9._-]{0,63}";

    private final FrontendArchiveValidator frontendArchiveValidator;

    /**
     * 创建部署配置服务。
     *
     * @param frontendArchiveValidator 前端保护路径规范化组件
     */
    public DeployConfigServiceImpl(FrontendArchiveValidator frontendArchiveValidator) {
        this.frontendArchiveValidator = frontendArchiveValidator;
    }

    @Override
    public List<DeployConfig> getAllConfigs() {
        return baseMapper.selectList(null);
    }

    @Override
    public Optional<DeployConfig> getConfigById(Long id) {
        return Optional.ofNullable(baseMapper.selectById(id));
    }

    /**
     * 根据人工可读编码查询部署配置。
     *
     * @param code 部署配置编码
     * @return 匹配的部署配置
     */
    @Override
    public Optional<DeployConfig> getConfigByCode(String code) {
        if (code == null || code.isEmpty() || !code.equals(code.trim())) {
            return Optional.empty();
        }
        return Optional.ofNullable(baseMapper.selectOne(
                new LambdaQueryWrapper<DeployConfig>().eq(DeployConfig::getCode, code)
        ));
    }

    /**
     * 解析对外部署配置引用，优先匹配编码，纯数字引用在无编码匹配时回退主键ID。
     *
     * @param reference 部署配置编码或兼容主键ID
     * @return 匹配的部署配置
     */
    @Override
    public Optional<DeployConfig> resolveConfigReference(String reference) {
        if (reference == null || reference.isEmpty() || !reference.equals(reference.trim())) {
            return Optional.empty();
        }
        Optional<DeployConfig> codedConfig = getConfigByCode(reference);
        if (codedConfig.isPresent() || !reference.matches(NUMERIC_REFERENCE_PATTERN)) {
            return codedConfig;
        }
        try {
            return getConfigById(Long.valueOf(reference));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    /**
     * 保存部署配置并校验必填、格式及编码唯一性。
     *
     * @param config 待新增或更新的部署配置
     * @return 已保存并完成规范化的部署配置
     * @throws IllegalArgumentException 配置编码缺失、包含空格、为纯数字、格式错误或业务字段无效时抛出
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public DeployConfig saveConfig(DeployConfig config) {
        normalizeConfig(config);
        validateConfig(config);
        if (config.getId() != null) {
            baseMapper.updateById(config);
        } else {
            baseMapper.insert(config);
        }
        return config;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteConfig(Long id) {
        baseMapper.deleteById(id);
    }

    @Override
    public DeployConfig findMatchingConfig(String fileName) {
        List<DeployConfig> configs = getAllConfigs();

        for (DeployConfig config : configs) {
            try {
                Pattern pattern = Pattern.compile(config.getFilePattern());
                if (pattern.matcher(fileName).matches()) {
                    return config;
                }
            } catch (Exception e) {
                continue;
            }
        }

        return null;
    }

    private void normalizeConfig(DeployConfig config) {
        config.setName(trimToEmpty(config.getName()));
        config.setFilePattern(trimToEmpty(config.getFilePattern()));
        config.setCommand(trimToEmpty(config.getCommand()));
        config.setDeployPath(trimToEmpty(config.getDeployPath()));
        config.setCommandExecutor(DeployConfig.CommandExecutor.normalize(config.getCommandExecutor()));
        config.setDeployType(DeployConfig.DeployType.normalize(config.getDeployType()));
        config.setWorkingDirectory(trimToEmpty(config.getWorkingDirectory()));
        List<String> preservePaths = config.getFrontendPreservePaths();
        if (preservePaths == null || preservePaths.isEmpty()) {
            preservePaths = Collections.singletonList("config.js");
        }
        config.setFrontendPreservePaths(frontendArchiveValidator.normalizePreservePaths(preservePaths));
    }

    private void validateConfig(DeployConfig config) {
        if (config.getCode() == null || config.getCode().isEmpty()) {
            throw new IllegalArgumentException("配置编码不能为空");
        }
        if (!config.getCode().matches(CONFIG_CODE_PATTERN)) {
            throw new IllegalArgumentException(
                    "配置编码不能包含空格或使用纯数字，只能包含字母、数字、点、下划线和短横线，最长64位"
            );
        }
        DeployConfig existing = baseMapper.selectOne(
                new LambdaQueryWrapper<DeployConfig>().eq(DeployConfig::getCode, config.getCode())
        );
        if (existing != null && !existing.getId().equals(config.getId())) {
            throw new IllegalArgumentException("配置编码已存在: " + config.getCode());
        }
        if (config.getName().isEmpty()) {
            throw new IllegalArgumentException("配置名称不能为空");
        }
        if (config.getFilePattern().isEmpty()) {
            throw new IllegalArgumentException("文件包格式不能为空");
        }
        if (config.getDeployPath().isEmpty()) {
            throw new IllegalArgumentException("部署路径不能为空");
        }
        if (BACKEND.getCode().equals(config.getDeployType()) && config.getCommand().isEmpty()) {
            throw new IllegalArgumentException("后端部署必须填写启动命令");
        }
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

}
