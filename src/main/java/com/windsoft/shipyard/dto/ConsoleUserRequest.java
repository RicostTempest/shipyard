package com.windsoft.shipyard.dto;

import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 登录、创建账号及密码修改输入
 */
@Data
public class ConsoleUserRequest {
    private String username;
    private String password;
    private String currentPassword;
    private boolean enabled = true;
}
