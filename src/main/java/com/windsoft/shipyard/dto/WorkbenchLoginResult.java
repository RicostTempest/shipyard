package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 平台首次返回的工作台令牌及有效期
 */
@Getter
@AllArgsConstructor
public class WorkbenchLoginResult {
    private final String token;
    private final long expiresAt;
}
