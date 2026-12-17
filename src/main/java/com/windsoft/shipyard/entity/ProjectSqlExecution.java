package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 按项目脚本内容及数据库目标记录批次执行结果
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "service_sql_execution", autoResultMap = true)
public class ProjectSqlExecution extends ConsolePersistentRecord {
    private Long configId;
    private Long scriptId;
    private String batchId;
    private String targetKey;
    private String connectionId;
    private String databaseName;
    private String schemaName;
    private String scriptHash;
    private String state;
    private String executionId;
    private String error;
    private Long startedAt;
    private Long finishedAt;
    /** 以字符串输出雪花主键，避免浏览器精度丢失。 @return 精确主键 */
    @Override
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using = com.fasterxml.jackson.databind.ser.std.ToStringSerializer.class)
    public Long getId() { return super.getId(); }
    /** 以字符串输出脚本雪花主键。 @return 精确脚本主键 */
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using = com.fasterxml.jackson.databind.ser.std.ToStringSerializer.class)
    public Long getScriptId() { return scriptId; }
}
