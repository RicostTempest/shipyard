package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.service.PythonDependencyRepository;
import com.windsoft.shipyard.service.PythonDependencyCheckService;
import com.windsoft.shipyard.service.PythonDependencyMigrationService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import lombok.Data;
import org.springframework.core.io.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 发布模块下的 Python 依赖仓库配置、资源管理与离线检测接口
 */
@RestController
@RequestMapping("/api/v2/dependency-repository")
public class PythonDependencyRepositoryController {
    private final PythonDependencyRepository repository;
    private final PythonDependencyCheckService checks;
    private final PythonDependencyMigrationService migrations;
    /**
     * 创建仓库接口。
     * @param repository 资源仓库
     * @param checks 临时容器检测任务
     * @param migrations 旧缓存迁移任务
     */
    public PythonDependencyRepositoryController(PythonDependencyRepository repository, PythonDependencyCheckService checks, PythonDependencyMigrationService migrations) {
        this.repository = repository; this.checks = checks; this.migrations = migrations;
    }

    /** 读取仓库状态。 @return 配置、容量及目录状态 @throws IOException 资源索引不可读 */
    @GetMapping("/settings")
    public JsonResult<Map<String, Object>> settings() throws IOException { return JsonResult.ok(repository.overview()); }

    /** 保存仓库策略。 @param input 目录及自动拉取开关 @return 保存后的状态 @throws IOException 保存失败 */
    @PutMapping("/settings")
    public JsonResult<Map<String, Object>> settings(@RequestBody PythonDependencyRepository.Settings input) throws IOException { return JsonResult.ok(repository.configure(input)); }

    /** 列出受管资源。 @return 包版本、平台标签及摘要 @throws IOException 索引读取失败 */
    @GetMapping("/packages")
    public JsonResult<List<PythonDependencyRepository.PackageInfo>> packages() throws IOException { return JsonResult.ok(repository.packages()); }

    /** 上传并校验一个依赖分发包。 @param file wheel 或源码归档 @return 已入库元数据 @throws IOException 文件保存失败 */
    @PostMapping(value = "/packages", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<PythonDependencyRepository.PackageInfo> upload(@RequestParam("file") MultipartFile file) throws IOException { return JsonResult.ok(repository.upload(file)); }

    /** 删除未被任务使用的包。 @param id 内容摘要 @return 删除结果 @throws IOException 文件删除失败 */
    @DeleteMapping("/packages/{id}")
    public JsonResult<Boolean> delete(@PathVariable String id) throws IOException { repository.delete(id); return JsonResult.ok(true); }

    /** 下载经过实际摘要核对的依赖资源。 @param id 内容摘要 @return 二进制附件 @throws IOException 文件读取失败 */
    @GetMapping("/packages/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable String id) throws IOException {
        Path file = repository.download(id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(Files.size(file))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.getFileName().toString(), StandardCharsets.UTF_8).build().toString())
            .cacheControl(CacheControl.noStore()).body(new FileSystemResource(file));
    }

    /** 提交版本检测。 @param input 服务、版本及可选镜像 @return 后台任务 @throws IOException 无法暂存版本包 */
    @PostMapping("/checks")
    public JsonResult<Map<String, Object>> check(@RequestBody CheckInput input) throws IOException {
        if (input.getConfigId() == null || input.getReleaseId() == null) throw new IllegalArgumentException("请选择服务与版本");
        return JsonResult.ok(checks.start(input.getConfigId(), input.getReleaseId(), input.getImage()));
    }

    /** 读取最近检测记录。 @return 当前服务保留的最多20次任务，重启后清空 */
    @GetMapping("/checks")
    public JsonResult<List<Map<String, Object>>> checks() { return JsonResult.ok(checks.list()); }

    /**
     * 提交只读旧缓存转换任务。
     * @param input 用于转换的已有 Python 镜像
     * @return 后台迁移任务
     * @throws IOException 暂存工具失败
     */
    @PostMapping("/migrations")
    public JsonResult<Map<String, Object>> migrate(@RequestBody MigrationInput input) throws IOException { return JsonResult.ok(migrations.start(input.getImage())); }

    /**
     * 查询后台迁移及逐项失败结果。
     * @return 最近迁移任务
     */
    @GetMapping("/migrations")
    public JsonResult<List<Map<String, Object>>> migrations() { return JsonResult.ok(migrations.list()); }

    /**
     * 迁移当前依赖仓库并在复制完成后切换目录。
     * @param input 包含新目录 target 的请求
     * @return 已受理的后台迁移任务
     * @throws IOException 暂存目录无法创建
     */
    @PostMapping("/relocation")
    public JsonResult<Map<String, Object>> relocate(@RequestBody Map<String, String> input) throws IOException {
        return JsonResult.ok(repository.relocate(input.get("target")));
    }

    /**
     * 查询最近一次仓库目录迁移。
     * @return 当前任务状态或空对象
     */
    @GetMapping("/relocation")
    public JsonResult<Map<String, Object>> relocation() { return JsonResult.ok(repository.relocation()); }

    /** @author xiesong @date 2026-11-19 @description 缓存迁移运行镜像参数 */
    @Data public static class MigrationInput { private String image; }

    /** @author xiesong @date 2026-11-19 @description 显式依赖检测参数 */
    @Data
    public static class CheckInput { private Long configId, releaseId; private String image; }
}
