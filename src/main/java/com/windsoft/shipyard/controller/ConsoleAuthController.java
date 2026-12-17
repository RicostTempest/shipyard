package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.*;
import com.windsoft.shipyard.service.CenterCapabilities;
import com.windsoft.shipyard.service.ConsoleAuthService;
import java.util.List;
import javax.servlet.http.*;
import javax.validation.Valid;
import lombok.Setter;
import org.springframework.web.bind.annotation.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 统一登录、密码修改及同权访问人员管理接口
 */
@RestController
@RequestMapping("/api/v2")
public class ConsoleAuthController {
    private final ConsoleAuthService auth;
    private final CenterCapabilities center;
    /** 创建账号接口。
     * @param auth 账号服务
     * @param center 中心角色和解锁服务
     */
    public ConsoleAuthController(ConsoleAuthService auth, CenterCapabilities center) {
        this.auth = auth;
        this.center = center;
    }
    /** 读取当前会话。
     * @param request 当前请求
     * @param response 自托管启动时携带当前启动实例标识
     * @return 身份与防伪标识
     */
    @GetMapping("/auth/session")
    public JsonResult<ConsoleSession> session(HttpServletRequest request, HttpServletResponse response) {
        String instance = System.getenv("SHIPYARD_LAUNCH_INSTANCE");
        if (instance != null && instance.matches("[0-9a-f-]{36}")) {
            response.setHeader("X-Shipyard-Launch-Instance", instance);
        }
        return withCenter(auth.current(request));
    }
    /** 登录并轮换会话。
     * @param request 当前请求
     * @param response 持久登录 Cookie 响应
     * @param input 登录输入
     * @return 登录状态
     */
    @PostMapping("/auth/login")
    public JsonResult<ConsoleSession> login(HttpServletRequest request,HttpServletResponse response,@RequestBody ConsoleUserRequest input) { return withCenter(auth.login(request,response,input)); }

    /**
     * 解锁并保存本发布中心的维护状态。
     * @param request 当前浏览器请求
     * @param input 解锁密钥输入
     * @return 当前账号身份及解锁后的中心能力
     * @throws org.springframework.web.server.ResponseStatusException 密钥错误、请求来自桌面工作台或状态保存失败
     */
    @PostMapping("/auth/center-unlock")
    public JsonResult<ConsoleSession> unlockCenter(HttpServletRequest request, @RequestBody CenterUnlockRequest input) {
        center.setUnlocked(request, input.key, true);
        return withCenter(auth.current(request));
    }

    /**
     * 锁定并保存本发布中心的维护状态。
     * @param request 当前浏览器请求
     * @param input 维护密钥输入
     * @return 当前账号身份及锁定后的中心能力
     * @throws org.springframework.web.server.ResponseStatusException 密钥错误、角色不允许锁定或状态保存失败
     */
    @PostMapping("/auth/center-lock")
    public JsonResult<ConsoleSession> lockCenter(HttpServletRequest request, @RequestBody CenterUnlockRequest input) {
        center.setUnlocked(request, input.key, false);
        return withCenter(auth.current(request));
    }

    private JsonResult<ConsoleSession> withCenter(ConsoleSession session) {
        session.setCenterRole(center.role());
        session.setFullCapabilities(center.hasFullAccess());
        return JsonResult.ok(session);
    }

    /** 切换中心维护状态的请求。 */
    @Setter
    static class CenterUnlockRequest {
        private String key;
    }
    /**
     * 使用账号密码登录工作台并颁发该安装的令牌。
     * @param request 当前登录请求
     * @param input 登录账号和安装标识
     * @return 仅在本次响应中返回的令牌及到期时间
     * @throws org.springframework.web.server.ResponseStatusException 登录失败或需要先改密
     */
    @PostMapping("/auth/workbench/login")
    public JsonResult<WorkbenchLoginResult> loginWorkbench(HttpServletRequest request,
            @Valid @RequestBody WorkbenchLoginRequest input) {
        return JsonResult.ok(auth.loginWorkbench(request, input));
    }
    /** 退出当前会话并撤销对应凭证。
     * @param request 当前请求
     * @param response 清除持久登录 Cookie 的响应
     * @return 空成功响应
     */
    @PostMapping("/auth/logout")
    public JsonResult<Void> logout(HttpServletRequest request,HttpServletResponse response) { auth.logout(request,response);return JsonResult.ok(); }
    /** 核对旧密码并修改。
     * @param request 当前请求
     * @param input 新旧密码
     * @return 空成功响应
     */
    @PostMapping("/auth/password")
    public JsonResult<Void> password(HttpServletRequest request,@RequestBody ConsoleUserRequest input) {
        auth.changePassword(auth.current(request).getUsername(), input);
        HttpSession session = request.getSession(false);
        if (session != null) session.invalidate();
        return JsonResult.ok();
    }
    /** 查询所有访问人员。
     * @return 同权账号列表
     */
    @GetMapping("/users")
    public JsonResult<List<ConsoleUserView>> users() { return JsonResult.ok(auth.list()); }
    /** 新增访问人员。
     * @param input 用户输入
     * @param request 当前请求
     * @return 已创建账号
     */
    @PostMapping("/users")
    public JsonResult<ConsoleUserView> create(@RequestBody ConsoleUserRequest input,HttpServletRequest request) { return JsonResult.ok(auth.save(input.getUsername(),input,auth.current(request).getUsername(),true)); }
    /** 更新账号状态或重置密码。
     * @param username 目标账号
     * @param input 用户输入
     * @param request 当前请求
     * @return 脱敏账号
     */
    @PutMapping("/users/{username}")
    public JsonResult<ConsoleUserView> update(@PathVariable String username,@RequestBody ConsoleUserRequest input,HttpServletRequest request) { return JsonResult.ok(auth.save(username,input,auth.current(request).getUsername(),false)); }
    /** 删除非当前账号。
     * @param username 目标账号
     * @param request 当前请求
     * @return 空成功响应
     */
    @DeleteMapping("/users/{username}")
    public JsonResult<Void> delete(@PathVariable String username,HttpServletRequest request) { auth.delete(username,auth.current(request).getUsername());return JsonResult.ok(); }
}
