package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 使用短事务持久化部署成功结果与失败历史
 */
@Service
public class DeploymentRecordPersistenceService {

    private final DeployHistoryMapper deployHistoryMapper;
    private final UploadedFileMapper uploadedFileMapper;
    private final DeployConfigMapper deployConfigMapper;

    /**
     * 创建部署结果持久化服务。
     *
     * @param deployHistoryMapper 部署历史数据访问接口
     * @param uploadedFileMapper 上传文件数据访问接口
     * @param deployConfigMapper 服务配置数据访问接口
     */
    public DeploymentRecordPersistenceService(DeployHistoryMapper deployHistoryMapper,
                                              UploadedFileMapper uploadedFileMapper,
                                              DeployConfigMapper deployConfigMapper) {
        this.deployHistoryMapper = deployHistoryMapper;
        this.uploadedFileMapper = uploadedFileMapper;
        this.deployConfigMapper = deployConfigMapper;
    }

    /**
     * 在一个短事务中保存成功历史并更新上传文件状态。
     *
     * @param history 成功部署历史
     * @param file 已部署上传文件
     */
    @Transactional(rollbackFor = Exception.class)
    public void saveSuccess(DeployHistory history, UploadedFile file) {
        if (deployHistoryMapper.insert(history) != 1) {
            throw new IllegalStateException("部署成功历史保存失败");
        }
        if (uploadedFileMapper.updateById(file) != 1) {
            throw new IllegalStateException("部署文件状态更新失败");
        }
        updateRuntimeArtifact(history.getConfigId(), null);
    }

    /**
     * 保存成功启动后服务使用的资源包。
     *
     * @param configId 服务配置主键
     * @param fileId 已启动资源包主键
     * @throws IllegalStateException 当前资源包登记失败时抛出
     */
    public void saveRuntimeArtifact(Long configId, Long fileId) {
        updateRuntimeArtifact(configId, fileId);
    }

    private void updateRuntimeArtifact(Long configId, Long fileId) {
        if (deployConfigMapper.update(null, new LambdaUpdateWrapper<DeployConfig>()
                .eq(DeployConfig::getId, configId)
                .set(DeployConfig::getCurrentArtifactFileId, fileId)) != 1) {
            throw new IllegalStateException("当前资源包登记失败");
        }
    }

    /**
     * 使用独立短事务保存失败部署历史。
     *
     * @param history 失败部署历史
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void saveFailure(DeployHistory history) {
        if (deployHistoryMapper.insert(history) != 1) {
            throw new IllegalStateException("部署失败历史保存失败");
        }
    }
}
