package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_platform_default 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_platform_default", autoResultMap = true)
public class ConsolePlatformDefault extends ConsolePersistentRecord {
    private String settingsCode;
    private String artifactName;
    private String uploadDirectory;
    private String startupScript;
}
