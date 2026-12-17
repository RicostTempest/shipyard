package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ProjectSqlExecution;
import com.windsoft.shipyard.mapper.ProjectSqlExecutionMapper;
import com.windsoft.shipyard.service.ProjectSqlExecutionRecordService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 按项目脚本内容及数据库目标记录批次执行结果持久化实现
 */
@Service
public class ProjectSqlExecutionRecordServiceImpl extends ServiceImpl<ProjectSqlExecutionMapper, ProjectSqlExecution> implements ProjectSqlExecutionRecordService {
}
