package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.service.PythonBaseImageService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 工作目录初始化的 Python 基础镜像状态、异步导入导出和流式附件接口
 */
@RestController
@RequestMapping("/api/v2/project-settings/python/base-images")
public class PythonBaseImageController {
    private final PythonBaseImageService service;

    /** 创建基础镜像控制器。
     * @param service 基础镜像初始化服务
     */
    public PythonBaseImageController(PythonBaseImageService service) { this.service = service; }

    /** 检查指定或默认基础镜像。
     * @param image 可选镜像引用
     * @return Docker 与镜像就绪状态
     */
    @GetMapping
    public JsonResult<Map<String, Object>> inspect(@RequestParam(required = false) String image) {
        return JsonResult.ok(service.inspect(image));
    }

    /**
     * 查询平台可访问的 Docker、Compose 和本机 Python 基础镜像。
     * @return 两项运行环境的版本及可供选择的镜像引用
     */
    @GetMapping("/environment")
    public JsonResult<Map<String, Object>> environment() {
        return JsonResult.ok(service.environment());
    }

    /** 检查可用于 ARM64 依赖导出的 Python 基础镜像。
     * @param image 项目原生运行镜像，留空使用默认镜像
     * @return ARM64 镜像信息和就绪状态
     */
    @GetMapping("/arm-build")
    public JsonResult<Map<String, Object>> inspectArmBuild(@RequestParam(required = false) String image) {
        return JsonResult.ok(service.inspectArmBuild(image));
    }

    /** 检查指定的 Java 基础镜像。
     * @param image 可选镜像引用，留空检查默认 Java 8 JRE
     * @return 镜像存在性、系统与架构状态
     */
    @GetMapping("/java")
    public JsonResult<Map<String, Object>> javaImage(@RequestParam(required = false) String image) {
        return JsonResult.ok(service.inspectJava(image));
    }

    /** 上传离线镜像并异步加载到服务器 Docker。
     * @param image 导入后校验的镜像引用
     * @param javaImage 是否按 Java 基础镜像校验
     * @param armBuild 是否为 Python 依赖导入独立 ARM64 标签
     * @param file Docker save 生成的镜像归档
     * @return 后台导入任务
     * @throws IOException 无法暂存文件
     */
    @PostMapping(value = "/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<Map<String, Object>> upload(@RequestParam(required = false) String image,
            @RequestParam(defaultValue = "false") boolean javaImage,
            @RequestParam(defaultValue = "false") boolean armBuild,
            @RequestParam("file") MultipartFile file) throws IOException {
        if (javaImage && armBuild) throw new IllegalArgumentException("请选择一种基础镜像导入方式");
        if (armBuild) return JsonResult.ok(service.startArmBuildImport(image, file));
        return JsonResult.ok(javaImage ? service.startJavaImport(image, file) : service.startImport(image, file));
    }

    /** 异步导出服务器上的基础镜像。
     * @param image 可选镜像引用
     * @return 后台导出任务
     * @throws IOException 无法创建暂存目录
     */
    @PostMapping("/exports")
    public JsonResult<Map<String, Object>> export(@RequestParam(required = false) String image) throws IOException {
        return JsonResult.ok(service.startExport(image));
    }

    /** 读取最近镜像任务。
     * @param javaImage 是否查询 Java 基础镜像导入任务
     * @return 最新任务在前的任务列表
     */
    @GetMapping("/tasks")
    public JsonResult<List<Map<String, Object>>> list(@RequestParam(defaultValue = "false") boolean javaImage) {
        return JsonResult.ok(javaImage ? service.listJavaImports() : service.list());
    }

    /** 查询镜像任务执行结果。
     * @param id 任务标识
     * @return 任务状态与执行输出
     */
    @GetMapping("/tasks/{id}")
    public JsonResult<Map<String, Object>> status(@PathVariable String id) { return JsonResult.ok(service.status(id)); }

    /** 流式下载已导出的 Docker 镜像，二进制附件保持原协议。
     * @param id 导出任务标识
     * @return Docker save 镜像归档
     * @throws IOException 读取附件失败
     */
    @GetMapping("/tasks/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable String id) throws IOException {
        Path file = service.download(id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(Files.size(file))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=python-base-image.tar")
                .cacheControl(CacheControl.noStore()).body(new FileSystemResource(file));
    }
}
