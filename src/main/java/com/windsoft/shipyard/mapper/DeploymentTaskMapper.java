package com.windsoft.shipyard.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.windsoft.shipyard.entity.DeploymentTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 异步部署任务数据访问接口
 */
@Mapper
public interface DeploymentTaskMapper extends BaseMapper<DeploymentTask> {

    /**
     * 删除指定完成时间之前的普通异步任务，平台更新记录单独保留。
     *
     * @param cutoffMillis 完成时间截止毫秒时间戳
     * @return 删除的任务数量
     */
    default int deleteFinishedBefore(@Param("cutoffMillis") long cutoffMillis) {
        return delete(new LambdaQueryWrapper<DeploymentTask>()
                .and(query -> query.isNull(DeploymentTask::getConfigId).or()
                        .notInSql(DeploymentTask::getConfigId, "SELECT id FROM deploy_config WHERE code = 'quick-deploy-platform'"))
                .isNotNull(DeploymentTask::getFinishTime)
                .lt(DeploymentTask::getFinishTime, cutoffMillis));
    }
}
