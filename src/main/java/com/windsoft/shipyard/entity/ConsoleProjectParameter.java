package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_project_parameter 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_project_parameter", autoResultMap = true)
public class ConsoleProjectParameter extends ConsolePersistentRecord {
    private Long configId;
    private String parameterName;
    private String displayLabel;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String defaultValue;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String projectValue;
    private Integer isSecret;
    private Integer isRequired;
    private Integer sortOrder;
}
