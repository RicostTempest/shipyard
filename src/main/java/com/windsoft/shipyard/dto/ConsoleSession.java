package com.windsoft.shipyard.dto;

import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 当前登录状态、会话防伪标识与首次改密提示
 */
@Data
public class ConsoleSession {
    private boolean authenticated;
    private boolean enabled;
    private String username;
    private String csrfToken;
    private boolean mustChangePassword;
    private boolean workbenchTokenSupported;
    private String centerRole;
    private boolean fullCapabilities;
}
