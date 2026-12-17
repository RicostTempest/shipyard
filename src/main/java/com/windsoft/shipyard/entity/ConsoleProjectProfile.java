package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_project_profile 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_project_profile", autoResultMap = true)
public class ConsoleProjectProfile extends ConsolePersistentRecord {
    private Long configId;
    private String runtimeType;
    private String scriptName;
    private String healthUrl;
}
