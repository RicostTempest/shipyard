package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_database_connection 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_database_connection", autoResultMap = true)
public class ConsoleDatabaseConnection extends ConsolePersistentRecord {
    private String connectionCode;
    private String connectionName;
    private String databaseType;
    private String host;
    private Integer port;
    private String databaseName;
    private String username;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String encryptedPassword;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String sslMode;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String oracleMode;
}
