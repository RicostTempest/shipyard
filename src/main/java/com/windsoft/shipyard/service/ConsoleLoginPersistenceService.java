package com.windsoft.shipyard.service;

import lombok.Data;
import com.windsoft.shipyard.dto.WorkbenchLoginResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import javax.annotation.PostConstruct;
import javax.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 浏览器持久登录凭证：仅 Cookie 保存随机令牌，服务器持久化摘要并支持撤销
 */
@Service
public class ConsoleLoginPersistenceService {
    public static final String COOKIE_NAME = "SHIPYARD_LOGIN";
    private static final String WORKBENCH_BEARER = "Bearer syw1_";
    private static final String WORKBENCH_DIGEST = "workbench:";
    private static final int MAX_TOKENS_PER_TYPE = 4096;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ConsoleRelationalStore store;
    private final int days;
    private final boolean secure;
    private TokenStore tokens = new TokenStore();

    /**
     * 创建持久登录凭证服务。
     * @param store 数据库关系存储
     * @param days 浏览器记住登录的天数
     * @param secure 是否强制 HTTPS Cookie
     */
    public ConsoleLoginPersistenceService(ConsoleRelationalStore store,
            @Value("${app.auth.remember-days:30}") int days,
            @Value("${server.servlet.session.cookie.secure:false}") boolean secure) {
        if (days < 1 || days > 365) throw new IllegalArgumentException("记住登录天数须为1至365天");
        this.store = store; this.days = days; this.secure = secure;
    }

    /** 加载令牌摘要；损坏时拒绝绕过校验。 */
    @PostConstruct
    public synchronized void initialize() {
        tokens = store.loadTokens();
        if (tokens == null || tokens.version != 1 || tokens.entries == null) throw new IllegalStateException("数据库登录凭证无效");
    }

    /**
     * 创建随机凭证并替换当前浏览器旧凭证，原子保存后才发送 Cookie。
     * @param request 当前请求
     * @param response Cookie 响应
     * @param username 已验证账号
     * @param revision 密码或账号状态版本
     * @return 登录有效期截止时间
     */
    public synchronized long issue(HttpServletRequest request, HttpServletResponse response, String username, long revision) {
        long expires = System.currentTimeMillis() + days * 86400000L;
        String raw = randomSecret();
        Map<String, Token> next = activeTokens();
        String old = cookie(request); if (old != null) next.remove(digest(old));
        addToken(next, digest(raw), username, revision, expires);
        writeCookie(request, response, raw, days * 86400L);
        return expires;
    }

    /**
     * 查询有效凭证，返回副本供账号服务核对用户状态和密码版本。
     * @param request 包含 HttpOnly Cookie 的请求
     * @return 有效令牌信息；无效或过期时为空
     */
    public synchronized Token resolve(HttpServletRequest request) {
        String raw = cookie(request);
        return raw == null ? null : resolveKey(digest(raw));
    }

    /**
     * 颁发令牌并替换同一账号、同一安装的旧令牌。
     * @param username 已验证的账号
     * @param revision 当前账号版本
     * @param installationId 工作台本机安装标识
     * @return 本次颁发的令牌及到期时间
     */
    public synchronized WorkbenchLoginResult issueWorkbench(String username, long revision, UUID installationId) {
        long expires = System.currentTimeMillis() + days * 86400000L;
        String slot = Base64.getUrlEncoder().withoutPadding().encodeToString(hash(username + ":" + installationId));
        String raw = "syw1_" + slot + "." + randomSecret();
        String slotPrefix = WORKBENCH_DIGEST + slot + ":";
        Map<String, Token> next = activeTokens();
        next.keySet().removeIf(key -> key.startsWith(slotPrefix));
        addToken(next, slotPrefix + digest(raw), username, revision, expires);
        return new WorkbenchLoginResult(raw, expires);
    }

    /**
     * 判断请求是否显式使用工作台身份，包括格式无效的工作台令牌。
     * @param request 访问请求
     * @return 是否声明工作台令牌
     */
    public static boolean isWorkbenchRequest(HttpServletRequest request) {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        return authorization != null && authorization.regionMatches(true, 0, WORKBENCH_BEARER, 0, WORKBENCH_BEARER.length());
    }

    /**
     * 查询工作台令牌有效期及其对应的账号版本。
     * @param request 携带工作台令牌的请求
     * @return 有效令牌的身份副本；无效或过期时为空
     */
    public synchronized Token resolveWorkbench(HttpServletRequest request) {
        return resolveKey(workbenchKey(request));
    }

    /**
     * 撤销当前工作台令牌。
     * @param request 携带待撤销令牌的请求
     */
    public synchronized void revokeWorkbench(HttpServletRequest request) {
        String key = workbenchKey(request);
        if (key != null && tokens.entries.containsKey(key)) {
            Map<String, Token> next = new LinkedHashMap<>(tokens.entries);
            next.remove(key);
            persist(next);
        }
    }

    /**
     * 撤销当前浏览器凭证并清除 Cookie，退出后不可通过旧令牌恢复。
     * @param request 当前请求
     * @param response 清除 Cookie 的响应
     */
    public synchronized void revoke(HttpServletRequest request, HttpServletResponse response) {
        String raw = cookie(request);
        if (raw != null && tokens.entries.containsKey(digest(raw))) {
            Map<String, Token> next = new LinkedHashMap<>(tokens.entries); next.remove(digest(raw)); persist(next);
        }
        writeCookie(request, response, "", 0);
    }

    private void persist(Map<String, Token> entries) {
        TokenStore next = new TokenStore(); next.entries = entries; store.saveTokens(next); tokens = next;
    }

    private Token resolveKey(String key) {
        Token token = tokens.entries.get(key);
        if (token == null || token.expiresAt <= System.currentTimeMillis()) return null;
        Token copy = new Token();
        copy.username = token.username;
        copy.revision = token.revision;
        copy.expiresAt = token.expiresAt;
        return copy;
    }

    private Map<String, Token> activeTokens() {
        long now = System.currentTimeMillis();
        Map<String, Token> next = new LinkedHashMap<>(tokens.entries);
        next.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue().expiresAt <= now);
        return next;
    }

    private void addToken(Map<String, Token> next, String key, String username, long revision, long expires) {
        boolean workbench = key.startsWith(WORKBENCH_DIGEST);
        List<String> sameType = new ArrayList<>();
        for (String stored : next.keySet()) {
            if (stored.startsWith(WORKBENCH_DIGEST) == workbench) sameType.add(stored);
        }
        if (sameType.size() >= MAX_TOKENS_PER_TYPE) next.remove(sameType.get(0));
        Token token = new Token();
        token.username = username;
        token.revision = revision;
        token.expiresAt = expires;
        next.put(key, token);
        persist(next);
    }

    private String workbenchKey(HttpServletRequest request) {
        if (!isWorkbenchRequest(request)) return null;
        String raw = request.getHeader(HttpHeaders.AUTHORIZATION).substring("Bearer ".length());
        if (!raw.matches("syw1_[A-Za-z0-9_-]{43}\\.[A-Za-z0-9_-]{43}")) return null;
        String slot = raw.substring("syw1_".length(), raw.indexOf('.'));
        return WORKBENCH_DIGEST + slot + ":" + digest(raw);
    }

    private String randomSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    private String cookie(HttpServletRequest request) {
        if (request.getCookies() != null) for (Cookie cookie : request.getCookies())
            if (COOKIE_NAME.equals(cookie.getName()) && cookie.getValue().matches("[A-Za-z0-9_-]{43}")) return cookie.getValue();
        return null;
    }
    private String digest(String raw) {
        return Base64.getEncoder().encodeToString(hash(raw));
    }
    private byte[] hash(String raw) {
        try { return MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("登录凭证摘要不可用", ex); }
    }
    private void writeCookie(HttpServletRequest request, HttpServletResponse response, String value, long seconds) {
        String context = request.getContextPath();
        response.addHeader("Set-Cookie", ResponseCookie.from(COOKIE_NAME, value).httpOnly(true).secure(secure || request.isSecure())
                .sameSite("Strict").path(context == null || context.isEmpty() ? "/" : context).maxAge(seconds).build().toString());
    }

    /** 持久化的令牌摘要集合，不存明文令牌。 */
    @Data
    public static class TokenStore { private int version = 1; private Map<String, Token> entries = new LinkedHashMap<>(); }
    /** 不含密码和原始令牌的登录身份快照。 */
    @Data
    public static class Token { private String username; private long revision; private long expiresAt; }
}
