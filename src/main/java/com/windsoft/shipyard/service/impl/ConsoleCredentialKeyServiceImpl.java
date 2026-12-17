package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ConsoleCredentialKey;
import com.windsoft.shipyard.mapper.ConsoleCredentialKeyMapper;
import com.windsoft.shipyard.service.ConsoleCredentialKeyService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_credential_key 的 MyBatis-Plus 服务实现
 */
@Service
public class ConsoleCredentialKeyServiceImpl extends ServiceImpl<ConsoleCredentialKeyMapper, ConsoleCredentialKey> implements ConsoleCredentialKeyService {
}
