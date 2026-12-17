package com.windsoft.shipyard.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 账号持久化记录；仅用于服务内部存储，禁止直接返回接口
 */
@Data
public class ConsoleAccount {
    private String username;
    private boolean enabled = true;
    private boolean mustChangePassword;
    private long revision = 1;
    private String salt;
    private String passwordHash;
}
