package com.windsoft.shipyard.dto;

import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 不包含密码哈希和盐的用户界面响应
 */
@Data
public class ConsoleUserView {
    private String username;
    private boolean enabled;
    private boolean mustChangePassword;
}
