package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ConsoleProjectParameter;
import com.windsoft.shipyard.mapper.ConsoleProjectParameterMapper;
import com.windsoft.shipyard.service.ConsoleProjectParameterService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_project_parameter 的 MyBatis-Plus 服务实现
 */
@Service
public class ConsoleProjectParameterServiceImpl extends ServiceImpl<ConsoleProjectParameterMapper, ConsoleProjectParameter> implements ConsoleProjectParameterService {
}
