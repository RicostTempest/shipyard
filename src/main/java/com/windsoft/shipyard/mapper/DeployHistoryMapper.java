package com.windsoft.shipyard.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.windsoft.shipyard.entity.DeployHistory;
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
     * 按发布时间和主键倒序查询部署历史。
     *
     * @return 按稳定顺序排列的部署历史
     */
    default List<DeployHistory> findByOrderByDeployTimeDesc() {
        return selectList(new LambdaQueryWrapper<DeployHistory>()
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
