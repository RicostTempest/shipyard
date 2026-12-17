package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.service.PythonDependencyExportService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;
import lombok.Data;
import org.springframework.core.io.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 项目完整及增量依赖导出任务；查询不触发构建，下载保持二进制协议
 */
@RestController
@RequestMapping("/api/v2/configs/{configId}")
public class PythonDependencyExportController {
    private final PythonDependencyExportService service;
    /** 创建导出控制器。 @param service 依赖导出编排 */
    public PythonDependencyExportController(PythonDependencyExportService service) {this.service=service;}
    /**
     * 显式提交下载任务：POST releases/{releaseId}/dependency-exports，body 如 {"mode":"DELTA","baseReleaseId":"123"}。
     * @param configId 项目主键
     * @param releaseId 目标版本主键
     * @param input 导出模式、可选前置版本和可选 X86 或 ARM 目标平台
     * @return JsonResult 包含任务状态；参数错误为统一400响应
     * @throws IOException 读取源版本失败
     */
    @PostMapping("/releases/{releaseId}/dependency-exports")
    public JsonResult<Map<String,Object>> start(@PathVariable Long configId,@PathVariable Long releaseId,@RequestBody ExportInput input) throws IOException {
        if (input.getTargetPlatform() == null) {
            return JsonResult.ok(service.start(configId, releaseId, input.getMode(), input.getBaseReleaseId()));
        }
        return JsonResult.ok(service.start(configId, releaseId, input.getMode(), input.getBaseReleaseId(), input.getTargetPlatform()));
    }
    /**
     * 查询导出任务状态，服务重启后未持久化的临时任务失效。
     * @param configId 项目主键
     * @param jobId 下载任务
     * @return RUNNING、SUCCESS 或 FAILED 及可展示消息
     */
    @GetMapping("/dependency-exports/{jobId}")
    public JsonResult<Map<String,Object>> status(@PathVariable Long configId,@PathVariable String jobId) { return JsonResult.ok(service.status(configId,jobId)); }
    /**
     * 下载已完成且摘要匹配的版本 ZIP，附件不包装 JSON。
     * @param configId 项目主键
     * @param jobId 下载任务
     * @return ZIP 附件；未完成或归属不符返回统一400响应
     * @throws IOException 文件不可读
     */
    @GetMapping("/dependency-exports/{jobId}/download")
    public ResponseEntity<Resource> download(@PathVariable Long configId,@PathVariable String jobId) throws IOException {
        Path file=service.download(configId,jobId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip")).contentLength(Files.size(file))
            .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(file.getFileName().toString(),StandardCharsets.UTF_8).build().toString())
            .cacheControl(CacheControl.noStore()).body(new FileSystemResource(file));
    }
    /** @author xiesong @date 2026-11-19 @description 依赖下载模式及增量前置版本契约 */
    @Data
    public static class ExportInput {
        /** NONE 不携带；FULL 全量；DELTA 仅携带相对前置版本新增的 wheel。 */
        private String mode;
        /** 仅 DELTA 必填，须为同一项目的另一版本主键。 */
        private Long baseReleaseId;
        /** 全量和增量依赖可指定 linux/amd64 或 linux/arm64。省略时使用 Docker 原生平台。 */
        private String targetPlatform;
    }
}
