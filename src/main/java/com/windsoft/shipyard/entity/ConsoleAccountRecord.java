package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_account 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_account", autoResultMap = true)
public class ConsoleAccountRecord extends ConsolePersistentRecord {
    private String username;
    private Integer isEnabled;
    private Integer isPasswordChangeRequired;
    private Long revision;
    private String passwordSalt;
    private String passwordHash;
}
