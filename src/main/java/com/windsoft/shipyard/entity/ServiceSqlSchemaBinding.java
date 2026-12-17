package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 服务 SQL 仓库在当前平台保存的数据库 Schema 关联
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "service_sql_schema_binding", autoResultMap = true)
public class ServiceSqlSchemaBinding extends ConsolePersistentRecord {
    private Long configId;
    private String connectionId;
    private String databaseName;
    private String schemaName;
}
