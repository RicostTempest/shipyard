package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.exception.ResourceNotFoundException;

import java.util.List;
import java.util.Optional;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署配置查询、解析与维护能力
 */
public interface DeployConfigService extends IService<DeployConfig> {
    String UNBOUND_JAVA_PATTERN = ".*\\.jar$";
    String UNBOUND_PYTHON_PATTERN = ".*\\.(whl|tar|tar\\.gz|tgz)$";
    /**
     * 获取管理操作必需的部署配置。
     *
     * @param id 部署配置主键
     * @return 已存在的配置
     * @throws ResourceNotFoundException 配置不存在时抛出
     */
    default DeployConfig requireConfig(Long id) {
        return getConfigById(id).orElseThrow(() -> new ResourceNotFoundException("部署配置不存在"));
    }

    /**
     * 解析并验证前端发布使用的配置。
     *
     * @param reference 配置编码或兼容主键
     * @return 前端部署配置
     * @throws ResourceNotFoundException 配置不存在时抛出
     * @throws IllegalArgumentException 配置类型不支持前端发布时抛出
     */
    default DeployConfig requireFrontendConfig(String reference) {
        DeployConfig config = resolveConfigReference(reference)
                .orElseThrow(() -> new ResourceNotFoundException("部署配置不存在"));
        if (DeployConfig.DeployType.fromCode(config.getDeployType()) != DeployConfig.DeployType.FRONTEND) {
            throw new IllegalArgumentException("该接口仅支持前端部署配置");
        }
        return config;
    }

    /**
     * 查询全部部署配置。
     *
     * @return 全部部署配置
     */
    List<DeployConfig> getAllConfigs();
    /**
     * 按主键查询部署配置。
     *
     * @param id 部署配置主键
     * @return 可能存在的部署配置
     */
    Optional<DeployConfig> getConfigById(Long id);

    /**
     * 根据人工可读编码查询部署配置。
     *
     * @param code 部署配置编码
     * @return 匹配的部署配置
     */
    Optional<DeployConfig> getConfigByCode(String code);

    /**
     * 解析对外部署配置引用，优先匹配编码，纯数字引用在无编码匹配时回退主键ID。
     *
     * @param reference 部署配置编码或兼容主键ID
     * @return 匹配的部署配置
     */
    Optional<DeployConfig> resolveConfigReference(String reference);

    /**
     * 校验并新增或修改部署配置。
     *
     * @param config 待保存部署配置
     * @return 已经保存的配置
     */
    DeployConfig saveConfig(DeployConfig config);
    /**
     * 删除部署配置。
     *
     * @param id 部署配置主键
     */
    void deleteConfig(Long id);
    /**
     * 按文件名确定唯一的自动发布目标，优先使用精确绑定。
     *
     * @param fileName 原始制品文件名
     * @return 唯一的匹配配置，无匹配或目标有歧义时为空
     */
    DeployConfig findMatchingConfig(String fileName);
}
