package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ConsoleDatabaseConnection;
import com.windsoft.shipyard.mapper.ConsoleDatabaseConnectionMapper;
import com.windsoft.shipyard.service.ConsoleDatabaseConnectionService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_database_connection 的 MyBatis-Plus 服务实现
 */
@Service
public class ConsoleDatabaseConnectionServiceImpl extends ServiceImpl<ConsoleDatabaseConnectionMapper, ConsoleDatabaseConnection> implements ConsoleDatabaseConnectionService {
}
