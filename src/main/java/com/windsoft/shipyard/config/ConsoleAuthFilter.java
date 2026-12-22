package com.windsoft.shipyard.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ConsoleSession;
import com.windsoft.shipyard.service.*;
import java.io.IOException;
import java.util.regex.Pattern;
import javax.servlet.*;
import javax.servlet.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 所有管理入口统一登录与会话 CSRF 校验
 */
@Component
public class ConsoleAuthFilter extends OncePerRequestFilter {
    private static final String CONFIG_MESSAGE_1 = ";[^/]*";
    private static final String API_V2_AUTH_LOGIN_VALUE = "/api/v2/auth/login";
    private static final String API_V2_WORKBENCH_LOGIN = "/api/v2/auth/workbench/login";
    private static final String API_V2_AUTH_SESSION_VALUE = "/api/v2/auth/session";
    private static final String LOGIN_VALUE = "/login";
    private static final String ORIGIN_VALUE = "Origin";
    private static final String CONFIG_MESSAGE_6 = "登录请求来源不匹配";
    private static final int FORBIDDEN_STATUS = 403;
    private static final String CONFIG_MESSAGE_8 = "请先登录";
    private static final int UNAUTHORIZED_STATUS = 401;
    private static final String CONFIG_MESSAGE_10 = "会话校验失败，请刷新页面";
    private static final String CONFIG_MESSAGE_11 = "请先修改初始密码";
    private static final String CENTER_LOCKED = "当前为发布执行中心，请在环境准备中解锁此功能";
    private static final Pattern PROJECT_SETTINGS_PATHS = Pattern.compile(
            "/api/(?:v2/)?configs/[^/]+|/api/v2/(?:deployment-projects/[^/]+"
            + "|configs/[^/]+/runtime(?:/health)?)");
    private static final Pattern CENTER_LOCKED_POSTS = Pattern.compile(
            "/api/v2/(?:projects/import"
            + "|docker-images/(?:imports|remove|artifacts|artifacts/restore)"
            + "|configs/[^/]+/(?:runtime/docker-run|parameters/import-env|sql-scripts|releases(?:/[^/]+/dependency-exports)?))");
    private static final Pattern CENTER_LOCKED_DELETES = Pattern.compile(
            "/api/v2/configs/[^/]+/(?:runtime|sql-scripts/[^/]+)");

    private final ConsoleAuthService auth;
    private final ObjectMapper mapper;
    private final CenterCapabilities center;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeploymentAdmissionService admission;
    /** 创建会话过滤器。
     * @param auth 账号服务
     * @param mapper JSON 响应序列化
     * @param center 中心角色和解锁状态
     */
    public ConsoleAuthFilter(ConsoleAuthService auth, ObjectMapper mapper, CenterCapabilities center) {
        this.auth = auth;
        this.mapper = mapper;
        this.center = center;
    }
    /** 校验管理请求、可用中心能力及浏览器写操作防伪标识。
     * @param request 当前请求
     * @param response 响应对象
     * @param chain 后续过滤链
     * @throws ServletException 过滤链错误
     * @throws IOException 响应写入错误
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain) throws ServletException,IOException {
        String uri=request.getServletPath();
        if(uri==null || uri.isEmpty()) { uri=request.getRequestURI().substring(request.getContextPath().length()).replaceAll(CONFIG_MESSAGE_1, ""); }
        uri=uri.replaceAll(CONFIG_MESSAGE_1, "").replaceAll("/{2,}", "/").replaceFirst("/+$", "");
        boolean protectedPath=uri.startsWith("/api/") || "/legacy".equals(uri);
        boolean platformUpdate=uri.equals("/api/v2/platform-update") || uri.startsWith("/api/v2/platform-update/")
                || uri.equals("/api/platform-update") || uri.startsWith("/api/platform-update/");
        boolean workbenchLogin = API_V2_WORKBENCH_LOGIN.equals(uri);
        // 平台更新永远需要实名 admin 会话，关闭普通认证也不能绕过。
        if(platformUpdate && !auth.isEnabled()) { reject(response,FORBIDDEN_STATUS,"平台更新必须启用账号认证并使用 admin 登录");return; }
        if(!protectedPath) { chain.doFilter(request,response);return; }
        boolean write=!("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()) || "OPTIONS".equals(request.getMethod()));
        if(!auth.isEnabled() && !workbenchLogin) {
            continueWithCenter(request, response, chain, uri, write);
            return;
        }
        response.setHeader("Cache-Control","no-store");
        if(API_V2_AUTH_SESSION_VALUE.equals(uri) || API_V2_AUTH_LOGIN_VALUE.equals(uri) || workbenchLogin) {
            if(uri.endsWith(LOGIN_VALUE) && request.getHeader(ORIGIN_VALUE)!=null && !sameOrigin(request)) { reject(response,FORBIDDEN_STATUS,CONFIG_MESSAGE_6);return; }
            chain.doFilter(request,response);return;
        }
        ConsoleSession session=auth.current(request);
        if(!session.isAuthenticated()) { reject(response,UNAUTHORIZED_STATUS,CONFIG_MESSAGE_8);return; }
        if(platformUpdate && !"admin".equals(session.getUsername())) { reject(response,FORBIDDEN_STATUS,"仅 admin 账号可管理平台更新");return; }
        boolean invalidCsrf=session.getCsrfToken()==null || !session.getCsrfToken().equals(request.getHeader("X-CSRF-Token"));
        if(write && invalidCsrf && !ConsoleLoginPersistenceService.isWorkbenchRequest(request)) { reject(response,FORBIDDEN_STATUS,CONFIG_MESSAGE_10);return; }
        boolean passwordAction="/api/v2/auth/password".equals(uri) || "/api/v2/auth/logout".equals(uri);
        if(session.isMustChangePassword() && !passwordAction) { reject(response,FORBIDDEN_STATUS,CONFIG_MESSAGE_11);return; }
        request.setAttribute(ConsoleIdentity.AUTHENTICATED,Boolean.TRUE);
        continueWithCenter(request, response, chain, uri, write);
    }

    private void continueWithCenter(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
            String uri, boolean write) throws IOException, ServletException {
        if (write && admission != null && admission.workspaceMigrationActive() && !uri.startsWith("/api/v2/auth/")) {
            reject(response, 409, "发布工作目录正在迁移，请等待任务完成");
            return;
        }
        if (!center.hasFullAccess() && ((write && isLockedOperation(request.getMethod(), uri))
                || uri.startsWith("/api/v2/docker-images/artifacts/") && uri.endsWith("/download"))) {
            reject(response, FORBIDDEN_STATUS, CENTER_LOCKED);
            return;
        }
        chain.doFilter(request, response);
    }
    private boolean isLockedOperation(String method, String uri) {
        switch (method) {
            case "POST": return CENTER_LOCKED_POSTS.matcher(uri).matches();
            case "PUT": return PROJECT_SETTINGS_PATHS.matcher(uri).matches();
            case "DELETE": return CENTER_LOCKED_DELETES.matcher(uri).matches();
            default: return false;
        }
    }

    private boolean sameOrigin(HttpServletRequest request) {
        try { java.net.URI origin=java.net.URI.create(request.getHeader("Origin"));return origin.getRawAuthority()!=null && origin.getRawAuthority().equalsIgnoreCase(request.getHeader("Host")); }
        catch(IllegalArgumentException ex) { return false; }
    }
    private void reject(HttpServletResponse response,int status,String message) throws IOException { response.setStatus(status);response.setContentType("application/json;charset=UTF-8");mapper.writeValue(response.getOutputStream(),JsonResult.fail(status,message)); }
}
