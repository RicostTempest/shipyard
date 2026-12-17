package com.windsoft.shipyard.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 独立系统管理权限，令牌未配置时拒绝敏感查询与操作
 */
@Service
public class SystemAccessService {
    private static final String SYSTEM_ACCESS_DISABLED = "系统管理未启用，请配置 QUICK_DEPLOY_SYSTEM_TOKEN";
    @Value("${app.system-management.token:}")
    private String token;

    /**
     * 校验系统管理令牌。
     * @param supplied 请求令牌
     * @throws ResponseStatusException 未启用或令牌不匹配
     */
    public void require(String supplied) {
        if (com.windsoft.shipyard.service.ConsoleIdentity.signedIn()) { return; }
        if (token == null || token.trim().isEmpty()) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,SYSTEM_ACCESS_DISABLED); }
        if (supplied == null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"系统管理令牌无效");
        }
    }
}
