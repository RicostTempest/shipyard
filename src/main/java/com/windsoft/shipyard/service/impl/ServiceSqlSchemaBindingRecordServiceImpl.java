package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.ServiceSqlSchemaBinding;
import com.windsoft.shipyard.mapper.ServiceSqlSchemaBindingMapper;
import com.windsoft.shipyard.service.ServiceSqlSchemaBindingRecordService;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 服务与 Schema 关联的 MyBatis-Plus 持久化实现
 */
@Service
public class ServiceSqlSchemaBindingRecordServiceImpl
        extends ServiceImpl<ServiceSqlSchemaBindingMapper, ServiceSqlSchemaBinding>
        implements ServiceSqlSchemaBindingRecordService {
}
