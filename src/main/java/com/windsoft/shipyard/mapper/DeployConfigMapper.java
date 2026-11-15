package com.windsoft.shipyard.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.windsoft.shipyard.entity.DeployConfig;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署配置单表持久化接口
 */
@Mapper
public interface DeployConfigMapper extends BaseMapper<DeployConfig> {
}
