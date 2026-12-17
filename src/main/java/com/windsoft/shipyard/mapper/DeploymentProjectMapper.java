package com.windsoft.shipyard.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.windsoft.shipyard.entity.DeploymentProject;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 发布项目单表持久化接口
 */
@Mapper
public interface DeploymentProjectMapper extends BaseMapper<DeploymentProject> {
}
