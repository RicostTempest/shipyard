package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ConsoleWorkDirectory;
import com.windsoft.shipyard.mapper.ConsoleWorkDirectoryMapper;
import com.windsoft.shipyard.service.ConsoleWorkDirectoryService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_work_directory 的 MyBatis-Plus 服务实现
 */
@Service
public class ConsoleWorkDirectoryServiceImpl extends ServiceImpl<ConsoleWorkDirectoryMapper, ConsoleWorkDirectory> implements ConsoleWorkDirectoryService {
}
