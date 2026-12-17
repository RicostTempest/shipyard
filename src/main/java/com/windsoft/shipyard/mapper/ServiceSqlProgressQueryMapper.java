package com.windsoft.shipyard.mapper;

import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.Progress;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 查询服务 SQL 仓库各目标已成功执行的当前脚本数
 */
public interface ServiceSqlProgressQueryMapper {
    /**
     * 按目标统计成功执行过当前内容摘要的不同脚本。
     *
     * @param configId 服务配置主键
     * @param targetKeys 当前页的目标指纹
     * @return 有成功记录的目标及脚本数
     */
    List<Progress> countCompleted(@Param("configId") Long configId,
                                  @Param("targetKeys") Collection<String> targetKeys);
}
