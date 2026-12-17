package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_runtime_binding 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_runtime_binding", autoResultMap = true)
public class ConsoleRuntimeBinding extends ConsolePersistentRecord {
    private Long configId;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String runtimeType;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String runtimeId;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String fingerprint;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String startCommand;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String healthUrl;
    private Integer isStartUncertain;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String controlDisabledReason;
}
