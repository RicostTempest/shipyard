package com.windsoft.shipyard.service;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 提供通过过滤器验证的请求级统一登录标识
 */
public final class ConsoleIdentity {
    public static final String AUTHENTICATED = "shipyard.authenticated";
    private ConsoleIdentity() { }
    /** 查询当前 HTTP 请求是否已通过统一账号认证。 @return 当前请求的登录校验结果 */
    public static boolean signedIn() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes)) { return false; }
        return Boolean.TRUE.equals(((ServletRequestAttributes) RequestContextHolder.getRequestAttributes()).getRequest().getAttribute(AUTHENTICATED));
    }
}
