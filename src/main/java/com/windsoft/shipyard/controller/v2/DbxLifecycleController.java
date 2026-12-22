package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ConsoleSession;
import com.windsoft.shipyard.service.ConsoleAuthService;
import com.windsoft.shipyard.service.DbxLifecycleService;
import com.windsoft.shipyard.service.PythonBaseImageService;
import java.util.Map;
import org.springframework.web.bind.annotation.RequestParam;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;

/**
 * @author xiesong
 * @date 2026-12-02
 * @description 提供 DBX 状态查询、重启、配置和卸载接口
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/dbx-installation/service")
public class DbxLifecycleController {
    private final ConsoleAuthService auth;
    private final DbxLifecycleService lifecycle;
    private final PythonBaseImageService transfers;

    /** 仅导入 DBX 镜像，保留工作台的账号权限校验。 */
    @PostMapping(value = "/image-imports", consumes = "application/octet-stream")
    public JsonResult<Map<String, Object>> importImage(@RequestParam String filename, HttpServletRequest request) throws IOException {
        if (!"admin".equals(requireSession(request).getUsername())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅 admin 可导入 DBX 镜像");
        }
        return JsonResult.ok(transfers.startDbxImport(filename, request.getContentLengthLong(), request.getInputStream()));
    }

    /**
     * 查询当前主机上的 DBX 服务状态和首次安装默认值。
     * @param request 当前平台会话请求
     * @return DBX 服务状态
     * @throws IOException 服务配置无法读取
     * @throws ResponseStatusException 当前会话未登录
     */
    @GetMapping
    public JsonResult<DbxLifecycleService.State> state(HttpServletRequest request) throws IOException {
        requireSession(request);
        return JsonResult.ok(lifecycle.state());
    }

    /**
     * 对当前主机上由 Shipyard 安装的 DBX 执行管理操作。
     * @param request 当前平台会话请求
     * @param action 重启、配置或卸载
     * @param settings 配置操作的参数
     * @return 操作完成后的服务状态
     * @throws IOException 服务配置读取或写入失败
     * @throws IllegalArgumentException 安装位置或端口无效
     * @throws ResponseStatusException 权限不足或主机操作失败
     */
    @PostMapping("/{action:install|start|stop|restart|configure|uninstall}")
    public JsonResult<DbxLifecycleService.State> manage(HttpServletRequest request, @PathVariable String action,
            @RequestBody(required = false) DbxLifecycleService.Settings settings) throws IOException {
        if (!"admin".equals(requireSession(request).getUsername())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅 admin 可管理 DBX 服务");
        }
        return JsonResult.ok(lifecycle.manage(action, settings));
    }

    /**
     * 读取固定 DBX 容器名称对应的最近 100 行日志。
     * @param request 当前平台会话
     * @return 容器日志快照
     * @throws IOException 容器状态读取失败
     * @throws ResponseStatusException 未登录或没有管理员权限
     */
    @GetMapping("/logs")
    public JsonResult<DbxLifecycleService.LogSnapshot> logs(HttpServletRequest request) throws IOException {
        if (!"admin".equals(requireSession(request).getUsername())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅 admin 可读取 DBX 容器日志");
        }
        return JsonResult.ok(lifecycle.logs());
    }

    private ConsoleSession requireSession(HttpServletRequest request) {
        ConsoleSession session = auth.current(request);
        if (!auth.isEnabled() || !session.isAuthenticated() || session.isMustChangePassword()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录 Shipyard");
        }
        return session;
    }
}
