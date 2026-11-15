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
     * 删除指定完成时间之前的异步任务记录。
     *
     * @param cutoffMillis 完成时间截止毫秒时间戳
     * @return 删除的任务数量
     */
    default int deleteFinishedBefore(@Param("cutoffMillis") long cutoffMillis) {
        return delete(new LambdaQueryWrapper<DeploymentTask>()
                .isNotNull(DeploymentTask::getFinishTime)
                .lt(DeploymentTask::getFinishTime, cutoffMillis));
    }
}
