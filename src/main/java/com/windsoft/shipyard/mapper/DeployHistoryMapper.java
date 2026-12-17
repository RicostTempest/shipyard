package com.windsoft.shipyard.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.dto.ProjectReleaseState;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署历史单表查询与持久化接口
 */
@Mapper
public interface DeployHistoryMapper extends BaseMapper<DeployHistory> {

    /**
     * 按成功部署的入库顺序查询每个项目的版本基线和后续独立更新。
     * @param releasePrefix 服务器登记的版本制品内容类型前缀
     * @return 有成功版本部署记录的项目状态
     */
    List<ProjectReleaseState> selectProjectReleaseStates(@Param("releasePrefix") String releasePrefix);

    /**
     * 读取最近完成的成功部署，失败记录不改变当前资源包。
     * @param configId 项目配置主键
     * @return 最近成功记录，项目尚未成功部署时返回 null
     */
    default DeployHistory findLatestSuccessful(Long configId) {
        return selectOne(new LambdaQueryWrapper<DeployHistory>()
                .eq(DeployHistory::getConfigId, configId)
                .eq(DeployHistory::getStatus, DeployHistory.DeployStatus.SUCCESS.name())
                .orderByDesc(DeployHistory::getId)
                .last("LIMIT 1"));
    }

    /**
     * 检查资源包是否为运行项目的当前包，或已被发布队列占用。
     * @param fileId 资源包主键
     * @return 是否应保留资源包
     */
    boolean isProtectedArtifact(@Param("fileId") Long fileId);

    /**
     * 按发布时间和主键倒序查询部署历史。
     *
     * @return 按稳定顺序排列的部署历史
     */
    default List<DeployHistory> findByOrderByDeployTimeDesc() {
        return selectList(new LambdaQueryWrapper<DeployHistory>()
                .and(query -> query.isNull(DeployHistory::getConfigId).or()
                        .notInSql(DeployHistory::getConfigId, "SELECT id FROM deploy_config WHERE code = 'quick-deploy-platform'"))
                .orderByDesc(DeployHistory::getDeployTime).orderByDesc(DeployHistory::getId));
    }

    /**
     * 查询最近的指定数量部署历史。
     *
     * @param limit 最大记录数量，负数沿用 SQLite 的不限制语义
     * @return 最近的部署历史
     */
    default List<DeployHistory> findRecentByDeployTimeDesc(int limit) {
        return selectList(new LambdaQueryWrapper<DeployHistory>()
                .and(query -> query.isNull(DeployHistory::getConfigId).or()
                        .notInSql(DeployHistory::getConfigId, "SELECT id FROM deploy_config WHERE code = 'quick-deploy-platform'"))
                .orderByDesc(DeployHistory::getDeployTime).orderByDesc(DeployHistory::getId)
                .last("LIMIT " + limit));
    }

    /**
     * 查询指定配置最近的部署历史。
     *
     * @param configId 部署配置主键
     * @param limit 最大记录数量，负数沿用 SQLite 的不限制语义
     * @return 指定配置的部署历史
     */
    default List<DeployHistory> findByConfigIdOrderByDeployTimeDesc(@Param("configId") Long configId,
                                                                @Param("limit") int limit) {
        return selectList(new LambdaQueryWrapper<DeployHistory>()
                .eq(DeployHistory::getConfigId, configId)
                .orderByDesc(DeployHistory::getDeployTime).orderByDesc(DeployHistory::getId)
                .last("LIMIT " + limit));
    }

    /**
     * 统计指定配置的部署历史数量。
     *
     * @param configId 部署配置主键
     * @return 部署历史数量
     */
    default int countByConfigId(@Param("configId") Long configId) {
        return selectCount(new LambdaQueryWrapper<DeployHistory>()
                .eq(DeployHistory::getConfigId, configId)).intValue();
    }
}
