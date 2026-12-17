package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ConsoleAccountRecord;
import com.windsoft.shipyard.mapper.ConsoleAccountRecordMapper;
import com.windsoft.shipyard.service.ConsoleAccountRecordService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_account 的 MyBatis-Plus 服务实现
 */
@Service
public class ConsoleAccountRecordServiceImpl extends ServiceImpl<ConsoleAccountRecordMapper, ConsoleAccountRecord> implements ConsoleAccountRecordService {
}
