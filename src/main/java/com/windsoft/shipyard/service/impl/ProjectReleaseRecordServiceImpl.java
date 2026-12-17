package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ProjectRelease;
import com.windsoft.shipyard.mapper.ProjectReleaseMapper;
import com.windsoft.shipyard.service.ProjectReleaseRecordService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目版本 ZIP 制品及服务器文件的可下载关联持久化实现
 */
@Service
public class ProjectReleaseRecordServiceImpl extends ServiceImpl<ProjectReleaseMapper, ProjectRelease> implements ProjectReleaseRecordService {
}
