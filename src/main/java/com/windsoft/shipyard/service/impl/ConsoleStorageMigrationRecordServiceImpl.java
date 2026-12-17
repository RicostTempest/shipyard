package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ConsoleStorageMigrationRecord;
import com.windsoft.shipyard.mapper.ConsoleStorageMigrationRecordMapper;
import com.windsoft.shipyard.service.ConsoleStorageMigrationRecordService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_storage_migration 的 MyBatis-Plus 服务实现
 */
@Service
public class ConsoleStorageMigrationRecordServiceImpl extends ServiceImpl<ConsoleStorageMigrationRecordMapper, ConsoleStorageMigrationRecord> implements ConsoleStorageMigrationRecordService {
}
