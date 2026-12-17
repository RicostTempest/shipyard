package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ProjectSqlScript;
import com.windsoft.shipyard.mapper.ProjectSqlScriptMapper;
import com.windsoft.shipyard.service.ProjectSqlScriptRecordService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目 SQL 仓库不可变文件元数据，不保存脚本正文持久化实现
 */
@Service
public class ProjectSqlScriptRecordServiceImpl extends ServiceImpl<ProjectSqlScriptMapper, ProjectSqlScript> implements ProjectSqlScriptRecordService {
}
