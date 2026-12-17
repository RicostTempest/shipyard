package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.windsoft.shipyard.entity.ProjectSqlScript;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目 SQL 仓库不可变文件元数据，不保存脚本正文持久化服务
 */
public interface ProjectSqlScriptRecordService extends IService<ProjectSqlScript> {
}
