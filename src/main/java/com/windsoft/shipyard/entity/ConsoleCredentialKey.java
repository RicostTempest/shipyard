package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_credential_key 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_credential_key", autoResultMap = true)
public class ConsoleCredentialKey extends ConsolePersistentRecord {
    private String keyCode;
    private String keyMaterial;
    private String algorithm;
}
