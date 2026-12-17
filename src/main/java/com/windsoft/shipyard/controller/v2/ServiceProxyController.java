package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ConsoleSession;
import com.windsoft.shipyard.service.ConsoleAuthService;
import com.windsoft.shipyard.service.ServiceProxyService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-26
 * @description 提供服务代理设置及 Nginx 会话校验接口
 */
@RestController
@RequestMapping("/api/v2/service-proxy")
public class ServiceProxyController {
    private final ConsoleAuthService auth;
    private final ServiceProxyService proxy;

    /**
     * 绑定代理服务和平台会话服务。
     * @param auth 平台会话服务
     * @param proxy 服务代理配置
     */
    public ServiceProxyController(ConsoleAuthService auth, ServiceProxyService proxy) {
        this.auth = auth;
        this.proxy = proxy;
    }

    /**
     * 查询当前启动模式和代理入口。
     * @param request 当前平台会话请求
     * @return 已保存的服务代理配置
     * @throws IOException 无法读取代理配置
     */
    @GetMapping
    public JsonResult<ServiceProxyService.State> state(HttpServletRequest request) throws IOException {
        session(request);
        return JsonResult.ok(proxy.state());
    }

    /**
     * 保存管理员编辑的整组代理配置。
     * @param request 当前平台会话请求
     * @param routes 完整代理规则列表
     * @return 已生效或待启用的代理配置
     * @throws ResponseStatusException 会话无效、没有管理权限或 Nginx 应用失败
     */
    @PutMapping
    public JsonResult<ServiceProxyService.State> save(HttpServletRequest request,
            @RequestBody List<ServiceProxyService.Route> routes) {
        if (!"admin".equals(session(request).getUsername())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅 admin 可编辑服务代理");
        }
        try {
            return JsonResult.ok(proxy.save(routes));
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "代理配置未能应用，请查看启动日志", ex);
        }
    }

    /**
     * 按 Nginx 子请求的响应状态校验服务代理访问。
     * @param request 带浏览器会话 Cookie 的代理请求
     * @return 校验成功响应
     * @throws ResponseStatusException 未登录或账号须先修改密码
     */
    @GetMapping("/access")
    public JsonResult<Void> access(HttpServletRequest request) {
        session(request);
        return JsonResult.ok();
    }

    private ConsoleSession session(HttpServletRequest request) {
        ConsoleSession session = auth.current(request);
        if (!auth.isEnabled() || !session.isAuthenticated()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录 Shipyard");
        }
        if (session.isMustChangePassword()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请先修改初始密码");
        }
        return session;
    }
}
