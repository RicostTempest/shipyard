package com.windsoft.shipyard.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.windsoft.shipyard.entity.DeploymentProjectMember;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 发布项目成员单表持久化接口
 */
@Mapper
public interface DeploymentProjectMemberMapper extends BaseMapper<DeploymentProjectMember> {
}
