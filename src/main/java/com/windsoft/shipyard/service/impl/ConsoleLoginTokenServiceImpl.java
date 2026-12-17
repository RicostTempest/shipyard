package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ConsoleLoginToken;
import com.windsoft.shipyard.mapper.ConsoleLoginTokenMapper;
import com.windsoft.shipyard.service.ConsoleLoginTokenService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_login_token 的 MyBatis-Plus 服务实现
 */
@Service
public class ConsoleLoginTokenServiceImpl extends ServiceImpl<ConsoleLoginTokenMapper, ConsoleLoginToken> implements ConsoleLoginTokenService {
}
