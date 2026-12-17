package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ConsoleSession;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import com.windsoft.shipyard.service.ConsoleAuthService;
import com.windsoft.shipyard.service.EnvironmentBundleService;
import com.windsoft.shipyard.service.PlatformBuildInformation;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 环境包导入导出、运行版本与任务进度接口
 */
@RestController
@RequestMapping("/api/v2/environment-bundles")
@RequiredArgsConstructor
public class EnvironmentBundleController {
    private final EnvironmentBundleService bundles;
    private final PlatformBuildInformation build;
    private final ConsoleAuthService auth;

    /** 查询当前运行的版本与构建时间。
     * @return 进程实际读取的 JAR 构建信息
     */
    @GetMapping("/version")
    public JsonResult<Map<String, Object>> version() {
        Map<String, Object> current = build.current();
        current.put("dockerInstallerExportable", bundles.dockerInstallerAvailable());
        return JsonResult.ok(current);
    }

    /** 创建包含所选组件的环境 ZIP。
     * @param selection 组件 ID 和所选镜像引用
     * @param request 当前账号的 HTTP 请求
     * @return 后台打包任务
     * @throws IOException 无法暂存打包内容
     */
    @PostMapping("/exports")
    public JsonResult<Map<String, Object>> export(@RequestBody Map<String, String> selection, HttpServletRequest request) throws IOException {
        ConsoleSession session = auth.current(request);
        return JsonResult.ok(bundles.export(selection, owner(session), admin(session)));
    }

    /** 上传 ZIP 并进入校验阶段。
     * @param file 标准环境包
     * @param component 可选卡片组件标识，留空预览整包
     * @param request 当前账号的 HTTP 请求
     * @return 待确认的导入任务
     * @throws IOException 文件无法暂存
     */
    @PostMapping(value = "/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<Map<String, Object>> preview(@RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String component, HttpServletRequest request) throws IOException {
        ConsoleSession session = auth.current(request);
        return JsonResult.ok(bundles.preview(file, owner(session), admin(session), component));
    }

    /** 确认导入校验通过的环境包。
     * @param id 环境包任务 ID
     * @param roots 经确认的目标工作目录路径
     * @param request 当前账号的 HTTP 请求
     * @return 开始执行的导入任务
     */
    @PostMapping("/tasks/{id}/apply")
    public JsonResult<Map<String, Object>> apply(@PathVariable String id, @RequestBody ProjectConsoleSettings roots, HttpServletRequest request) {
        ConsoleSession session = auth.current(request);
        return JsonResult.ok(bundles.apply(id, owner(session), admin(session), roots));
    }

    /** 获取本账号下最近一次环境包操作。
     * @param request 当前账号的 HTTP 请求
     * @return 最新任务或空值
     */
    @GetMapping("/tasks/latest")
    public JsonResult<Map<String, Object>> latest(HttpServletRequest request) { return JsonResult.ok(bundles.latest(owner(auth.current(request)))); }

    /** 获取对应的环境包任务进度。
     * @param id 环境包任务 ID
     * @param request 当前账号的 HTTP 请求
     * @return 环境包阶段及组件状态
     */
    @GetMapping("/tasks/{id}")
    public JsonResult<Map<String, Object>> status(@PathVariable String id, HttpServletRequest request) {
        return JsonResult.ok(bundles.status(id, owner(auth.current(request))));
    }

    /** 放弃尚未开始的环境包导入。
     * @param id 环境包任务 ID
     * @param request 当前账号的 HTTP 请求
     * @return 无数据的成功响应
     */
    @PostMapping("/tasks/{id}/discard")
    public JsonResult<Void> discard(@PathVariable String id, HttpServletRequest request) {
        bundles.discard(id, owner(auth.current(request)));
        return JsonResult.ok();
    }

    /** 以流式附件下载已完成的环境 ZIP。
     * @param id 导出任务 ID
     * @param request 当前账号的 HTTP 请求
     * @return ZIP 附件
     * @throws IOException ZIP 已过期或无法访问
     */
    @GetMapping("/tasks/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable String id, HttpServletRequest request) throws IOException {
        Path path = bundles.download(id, owner(auth.current(request)));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip")).contentLength(Files.size(path))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=shipyard-environment-" + id + ".zip")
                .body(new FileSystemResource(path));
    }

    /** 下载标准 ZIP 中已校验的宿主机安装脚本。
     * @param id 导入任务 ID
     * @param request 当前账号的 HTTP 请求
     * @return 安装脚本附件
     * @throws IOException 文件不可访问
     */
    @GetMapping("/tasks/{id}/docker-installer")
    public ResponseEntity<Resource> dockerInstaller(@PathVariable String id, HttpServletRequest request) throws IOException {
        Path path = bundles.dockerInstaller(id, owner(auth.current(request)));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(Files.size(path))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=shipyard-docker.sh").body(new FileSystemResource(path));
    }

    private String owner(ConsoleSession session) {
        if (!session.isEnabled()) return "local";
        if (!session.isAuthenticated() || session.isMustChangePassword() || session.getUsername() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新登录后操作环境包");
        }
        return session.getUsername();
    }
    private boolean admin(ConsoleSession session) {
        return session.isEnabled() && session.isAuthenticated() && "admin".equals(session.getUsername()) && !session.isMustChangePassword();
    }
}
