package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ConsoleSession;
import com.windsoft.shipyard.service.ConsoleAuthService;
import com.windsoft.shipyard.service.DbxOfflinePackages;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;

/**
 * @author xiesong
 * @date 2026-12-02
 * @description 提供管理员手动上传 DBX 和 Oracle Agent 离线包的入口
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/dbx-installation/packages")
public class DbxOfflinePackageController {
    private final ConsoleAuthService auth;
    private final DbxOfflinePackages packages;

    /**
     * 查询目标架构的包名和暂存状态。
     * @param request 当前平台会话请求
     * @return 离线包暂存状态
     * @throws ResponseStatusException 会话未通过管理员校验
     */
    @GetMapping
    public JsonResult<DbxOfflinePackages.State> state(HttpServletRequest request) {
        requireAdmin(request);
        return JsonResult.ok(packages.state());
    }

    /**
     * 校验并保存人工上传的 DBX 浏览器版或 Oracle Agent 离线包。
     * @param request 当前平台会话请求
     * @param dbx DBX Linux 浏览器版归档，首次上传必填
     * @param oracle 可选的 Oracle Agent 归档
     * @return 已暂存的离线包路径
     * @throws IOException 暂存目录无法写入
     * @throws IllegalArgumentException 缺少主包或上传文件校验失败
     * @throws ResponseStatusException 会话未通过管理员校验
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<DbxOfflinePackages.State> upload(HttpServletRequest request,
            @RequestParam(value = "dbx", required = false) MultipartFile dbx,
            @RequestParam(value = "oracle", required = false) MultipartFile oracle) throws IOException {
        requireAdmin(request);
        return JsonResult.ok(packages.stage(dbx, oracle));
    }

    private void requireAdmin(HttpServletRequest request) {
        ConsoleSession session = auth.current(request);
        if (!auth.isEnabled() || !session.isAuthenticated()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录 Shipyard");
        }
        if (session.isMustChangePassword() || !"admin".equals(session.getUsername())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅完成密码初始化的 admin 可管理 DBX 离线包");
        }
    }
}
