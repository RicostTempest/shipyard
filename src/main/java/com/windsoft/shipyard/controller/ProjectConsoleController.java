package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.Parameter;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.ProjectProfile;
import com.windsoft.shipyard.service.CenterCapabilities;
import com.windsoft.shipyard.service.ProjectConsoleService;
import java.io.IOException;
import java.util.*;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 工作目录设置、脚本上传安装、参数配置及项目 JSON 导出接口
 */
@RestController
@RequestMapping("/api/v2")
public class ProjectConsoleController {
    private final ProjectConsoleService service;
    private final CenterCapabilities center;
    /** 创建项目控制台接口。
     * @param service 项目扩展服务
     * @param center 中心角色和解锁状态
     */
    public ProjectConsoleController(ProjectConsoleService service, CenterCapabilities center) {
        this.service = service;
        this.center = center;
    }
    /** 读取工作目录。
     * @return Java/Python 目录
     */
    @GetMapping("/project-settings")
    public JsonResult<ProjectConsoleSettings> settings() { return JsonResult.ok(service.roots()); }
    /** 检查待保存的工作目录并列出需要创建的路径。
     * @param input Java 与 Python 的目标目录
     * @return 尚不存在的规范化绝对路径
     * @throws IllegalArgumentException 路径不合法、无法访问或两个目录重叠
     */
    @PostMapping("/project-settings/check-directories")
    public JsonResult<List<String>> checkDirectories(@RequestBody ProjectConsoleSettings input) {
        return JsonResult.ok(service.missingRoots(input));
    }
    /** 保存工作目录，仅创建用户明确确认的缺失目录。
     * @param input 目录配置及已确认创建的路径
     * @return 已保存目录
     * @throws IllegalArgumentException 路径不合法、缺失路径未经确认或无法创建
     */
    @PutMapping("/project-settings")
    public JsonResult<ProjectConsoleSettings> settings(@RequestBody WorkDirectoryRequest input) {
        return JsonResult.ok(service.roots(input, input.confirmedDirectories));
    }

    /** 仅用于工作目录保存请求，确认信息不参与配置持久化。 */
    public static final class WorkDirectoryRequest extends ProjectConsoleSettings {
        @com.fasterxml.jackson.annotation.JsonProperty
        private Set<String> confirmedDirectories;
    }
    /** 读取项目参数。
     * @param id 项目主键
     * @return 脱敏配置
     */
    @GetMapping("/configs/{id}/parameters")
    public JsonResult<ProjectProfile> parameters(@PathVariable Long id) { return JsonResult.ok(service.profile(id)); }
    /**
     * 获取项目文件管理的默认工作空间。
     * @param id 项目主键
     * @return 项目工作空间绝对路径
     */
    @GetMapping("/configs/{id}/workspace")
    public JsonResult<String> workspace(@PathVariable Long id) { return JsonResult.ok(service.workspace(id)); }

    /** 保存参数配置，发布执行中心锁定时仅保存现有参数的值。
     * @param id 项目主键
     * @param input 项目参数
     * @return 已保存配置
     */
    @PutMapping("/configs/{id}/parameters")
    public JsonResult<ProjectProfile> parameters(@PathVariable Long id, @RequestBody ProjectProfile input) {
        return JsonResult.ok(center.hasFullAccess() ? service.profile(id, input)
                : service.updateParameterValues(id, input.getParameters()));
    }
    /**
     * 导入 dotenv 文件并合并为服务启动参数。
     *
     * @param id 服务配置主键
     * @param file dotenv 文件
     * @return 导入后的脱敏服务参数
     * @throws IOException 文件读取或解码失败
     */
    @PostMapping("/configs/{id}/parameters/import-env")
    public JsonResult<ProjectProfile> importEnv(@PathVariable Long id, @RequestParam MultipartFile file) throws IOException {
        return JsonResult.ok(service.importEnv(id, file));
    }
    /** 解析本次上传的 dotenv 文件并填充参数草稿。
     * @param file 用户上传的 UTF-8 参数文件
     * @return 禁止缓存的参数草稿
     * @throws IOException 文件读取或解码失败
     * @throws IllegalArgumentException 文件或参数无效
     */
    @PostMapping(value = "/configs/parameters/preview-env", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JsonResult<List<Parameter>>> previewEnv(@RequestParam MultipartFile file) throws IOException {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(JsonResult.ok(service.previewEnv(file)));
    }

    /** 解析 dotenv 文本并返回参数草稿。
     * @param input 待解析的 dotenv 文本
     * @return 禁止缓存的参数草稿
     * @throws IOException 文本解码失败
     * @throws IllegalArgumentException 文本为空、过大或格式无效
     */
    @PostMapping(value = "/configs/parameters/preview-env", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonResult<List<Parameter>>> previewEnvText(@RequestBody EnvTextRequest input) throws IOException {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(JsonResult.ok(service.previewEnvText(input.text)));
    }

    /** 参数导入文本请求。 */
    public static final class EnvTextRequest {
        @com.fasterxml.jackson.annotation.JsonProperty
        private String text;
    }

    /** 上传脚本，不执行。
     * @param runtime 运行环境
     * @param file UTF-8 脚本
     * @return 保存文件名
     * @throws IOException 上传读取失败
     */
    @PostMapping("/project-settings/scripts/{runtime}")
    public JsonResult<String> upload(@PathVariable String runtime,@RequestParam MultipartFile file) throws IOException { return JsonResult.ok(service.upload(runtime,file)); }
    /** 同步当前中心版本的内置脚本，同名旧文件先备份。
     * @param runtime 运行环境
     * @return 安装文件列表
     * @throws IOException 内置脚本读取失败
     */
    @PostMapping("/project-settings/scripts/{runtime}/install")
    public JsonResult<List<String>> install(@PathVariable String runtime) throws IOException { return JsonResult.ok(service.install(runtime)); }
    /** 导出单项目 JSON 数据。
     * @param id 项目主键
     * @return 脱敏导出结构
     */
    @GetMapping("/configs/{id}/export")
    public JsonResult<Map<String,Object>> export(@PathVariable Long id) { return JsonResult.ok(service.export(id)); }
}
