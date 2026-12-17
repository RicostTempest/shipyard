package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ConsoleProjectProfile;
import com.windsoft.shipyard.mapper.ConsoleProjectProfileMapper;
import com.windsoft.shipyard.service.ConsoleProjectProfileService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_project_profile 的 MyBatis-Plus 服务实现
 */
@Service
public class ConsoleProjectProfileServiceImpl extends ServiceImpl<ConsoleProjectProfileMapper, ConsoleProjectProfile> implements ConsoleProjectProfileService {
}
