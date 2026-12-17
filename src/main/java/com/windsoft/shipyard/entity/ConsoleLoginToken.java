package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_login_token 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_login_token", autoResultMap = true)
public class ConsoleLoginToken extends ConsolePersistentRecord {
    private String tokenDigest;
    private String username;
    private Long accountRevision;
    private Long expiresAt;
}
