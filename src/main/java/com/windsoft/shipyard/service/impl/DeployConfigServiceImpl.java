package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.ServiceSqlSchemaBinding;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.mapper.DeploymentProjectMemberMapper;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.ServiceSqlSchemaBindingRecordService;
import com.windsoft.shipyard.service.frontend.FrontendArchiveValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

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
    private final com.windsoft.shipyard.service.ProjectSqlScriptRecordService projectScripts;
    private final com.windsoft.shipyard.service.ProjectReleaseRecordService projectReleases;
    private final com.windsoft.shipyard.service.ProjectConsoleService projectConsole;
    private final DeploymentProjectMemberMapper projectMembers;
    private final ServiceSqlSchemaBindingRecordService schemaBindings;

    /**
     * 创建部署配置服务。
     *
     * @param frontendArchiveValidator 前端保护路径规范化组件
     * @param projectScripts SQL仓库元数据
     * @param projectReleases 版本制品元数据
     * @param projectConsole 项目启动脚本配置，延迟注入以解除双方的初始化依赖
     * @param projectMembers 服务所属项目的关系表
     * @param schemaBindings 服务 SQL 仓库的 Schema 关联
     */
    public DeployConfigServiceImpl(FrontendArchiveValidator frontendArchiveValidator,
            com.windsoft.shipyard.service.ProjectSqlScriptRecordService projectScripts,
            com.windsoft.shipyard.service.ProjectReleaseRecordService projectReleases,
            @org.springframework.context.annotation.Lazy com.windsoft.shipyard.service.ProjectConsoleService projectConsole,
            DeploymentProjectMemberMapper projectMembers, ServiceSqlSchemaBindingRecordService schemaBindings) {
        this.frontendArchiveValidator = frontendArchiveValidator;
        this.projectScripts = projectScripts;
        this.projectReleases = projectReleases;
        this.projectConsole = projectConsole;
        this.projectMembers = projectMembers;
        this.schemaBindings = schemaBindings;
    }

    /**
     * 查询普通业务项目，不向项目列表及工作台暴露内部平台更新配置。
     * @return 普通业务项目列表
     */
    @Override
    public List<DeployConfig> getAllConfigs() {
        return baseMapper.selectList(new LambdaQueryWrapper<DeployConfig>()
                .ne(DeployConfig::getCode, com.windsoft.shipyard.service.PlatformUpdateSettingsService.CONFIG_CODE));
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
     * 保存部署配置并校验必填、格式、编码唯一性及启动脚本对应的部署路径。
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
            projectConsole.validateConfiguration(config);
            DeployConfig previous = baseMapper.selectById(config.getId());
            if (previous != null && !java.util.Objects.equals(previous.getCode(), config.getCode())
                    && (projectScripts.lambdaQuery().eq(com.windsoft.shipyard.entity.ProjectSqlScript::getConfigId, config.getId()).count() > 0
                    || projectReleases.lambdaQuery().eq(com.windsoft.shipyard.entity.ProjectRelease::getConfigId, config.getId()).count() > 0)) {
                throw new IllegalArgumentException("服务已有 SQL 仓库或版本制品，不能修改编码以免服务器资源关联失效");
            }
            baseMapper.updateById(config);
        } else {
            baseMapper.insert(config);
        }
        return config;
    }

    /**
     * 删除服务配置，以及项目归属和 Schema 关联。
     * @param id 服务配置主键
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteConfig(Long id) {
        projectMembers.deleteById(id);
        schemaBindings.remove(new LambdaQueryWrapper<ServiceSqlSchemaBinding>()
                .eq(ServiceSqlSchemaBinding::getConfigId, id));
        baseMapper.deleteById(id);
    }

    /**
     * 按文件名确定唯一的自动发布目标，跳过内置脚本服务的通用文件后缀规则。
     *
     * @param fileName 原始制品文件名
     * @return 唯一的精确绑定或兼容规则匹配，无可用目标或有歧义时为空
     */
    @Override
    public DeployConfig findMatchingConfig(String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) {
            return null;
        }
        String exactPattern = "^" + Pattern.quote(fileName) + "$";
        List<DeployConfig> exactMatches = new ArrayList<>();
        List<DeployConfig> ruleMatches = new ArrayList<>();
        for (DeployConfig config : getAllConfigs()) {
            String rule = config.getFilePattern();
            DeployConfig.DeployType type = DeployConfig.DeployType.fromCode(config.getDeployType());
            if (rule == null || ".*".equals(rule) || type == DeployConfig.DeployType.DOCKER_COMMAND) {
                continue;
            }
            if (exactPattern.equals(rule)) {
                exactMatches.add(config);
                continue;
            }
            if (type.isBuiltinScript() && (UNBOUND_JAVA_PATTERN.equals(rule)
                    || UNBOUND_PYTHON_PATTERN.equals(rule))) {
                continue;
            }
            try {
                if (Pattern.compile(rule).matcher(fileName).matches()) {
                    ruleMatches.add(config);
                }
            } catch (PatternSyntaxException ignored) {
                // 旧配置中的无效规则不能参与自动发布。
            }
        }
        List<DeployConfig> candidates = exactMatches.isEmpty() ? ruleMatches : exactMatches;
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    private void normalizeConfig(DeployConfig config) {
        config.setName(trimToEmpty(config.getName()));
        config.setFilePattern(trimToEmpty(config.getFilePattern()));
        config.setCommand(trimToEmpty(config.getCommand()));
        config.setDeployPath(trimToEmpty(config.getDeployPath()));
        DeployConfig.DeployType type = DeployConfig.DeployType.fromCode(config.getDeployType());
        config.setDeployType(type.getCode());
        config.setCommandExecutor(type == DeployConfig.DeployType.DOCKER_COMMAND ? DeployConfig.CommandExecutor.DIRECT.getCode()
                : DeployConfig.CommandExecutor.normalize(config.getCommandExecutor()));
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
        DeployConfig.DeployType deployType = DeployConfig.DeployType.fromCode(config.getDeployType());
        if (deployType == DeployConfig.DeployType.DOCKER_COMMAND) {
            com.windsoft.shipyard.service.DockerRunCommand.parse(config.getCommand());
        }
        if ((BACKEND == deployType || DeployConfig.DeployType.FREE_SCRIPT == deployType) && config.getCommand().isEmpty()) {
            throw new IllegalArgumentException("后端部署必须填写启动命令");
        }
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

}
