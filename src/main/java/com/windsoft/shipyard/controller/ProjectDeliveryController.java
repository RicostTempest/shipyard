package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.DatabaseModels.ScriptPreview;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.*;
import com.windsoft.shipyard.entity.*;
import com.windsoft.shipyard.service.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import javax.servlet.http.HttpSession;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目 SQL 仓库、执行批次、版本制品和统一JSON/ZIP导入接口
 */
@RestController
@RequestMapping("/api/v2")
public class ProjectDeliveryController {
    private final ProjectSqlRepositoryService scripts;
    private final ProjectReleaseService releases;
    private final DatabaseExecutionService executor;
    /**
     * 创建项目交付接口。
     * @param scripts SQL 仓库
     * @param releases 版本管理
     * @param executor SQL 预览器
     */
    public ProjectDeliveryController(ProjectSqlRepositoryService scripts,ProjectReleaseService releases,DatabaseExecutionService executor) {
        this.scripts=scripts; this.releases=releases; this.executor=executor;
    }
    /**
     * 查询指定数据库目标的脚本执行状态。
     * @param id 项目主键
     * @param connectionId 可选数据库连接
     * @param database 可选目标数据库
     * @param schema 可选Schema
     * @return 仓库与状态
     */
    @GetMapping("/configs/{id}/sql-scripts")
    public JsonResult<List<ScriptView>> scripts(@PathVariable Long id,@RequestParam(required=false) String connectionId,
            @RequestParam(required=false) String database,@RequestParam(required=false) String schema) {
        return JsonResult.ok(scripts.list(id,connectionId,database,schema));
    }
    /**
     * 上传脚本但不执行，重复同内容上传幂等。
     * @param id 项目主键
     * @param file UTF-8 SQL文件
     * @return 文件记录
     * @throws IOException 文件读写失败
     */
    @PostMapping(value="/configs/{id}/sql-scripts",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<ProjectSqlScript> upload(@PathVariable Long id,@RequestParam MultipartFile file) throws IOException { return JsonResult.ok(scripts.upload(id,file)); }
    /**
     * 在维护能力已解锁时删除当前服务中没有执行记录的 SQL 脚本。
     * @param id 所属服务主键
     * @param scriptId 待删除的脚本主键
     * @return 删除成功的统一响应
     * @throws IOException 脚本暂存失败
     * @throws IllegalArgumentException 脚本不属于当前服务或受执行记录保护
     */
    @DeleteMapping("/configs/{id}/sql-scripts/{scriptId}")
    public JsonResult<Void> deleteScript(@PathVariable Long id, @PathVariable Long scriptId) throws IOException {
        scripts.delete(id, scriptId);
        return JsonResult.ok();
    }
    /**
     * 读取经摘要验证的脚本预览。
     * @param id 项目主键
     * @param scriptId 脚本主键
     * @return 脚本内容和摘要
     * @throws IOException 文件不可读
     */
    @GetMapping("/configs/{id}/sql-scripts/{scriptId}/preview")
    public JsonResult<ScriptPreview> preview(@PathVariable Long id,@PathVariable Long scriptId) throws IOException { return JsonResult.ok(executor.preview(scripts.path(id,scriptId).toString())); }
    /**
     * 下载项目内脚本，二进制响应不使用 JSON 外层。
     * @param id 项目主键
     * @param scriptId 脚本主键
     * @return 脚本附件
     * @throws IOException 文件不可读
     */
    @GetMapping("/configs/{id}/sql-scripts/{scriptId}/download")
    public ResponseEntity<Resource> scriptDownload(@PathVariable Long id,@PathVariable Long scriptId) throws IOException { return attachment(scripts.path(id,scriptId),MediaType.APPLICATION_OCTET_STREAM); }
    /**
     * 显式确认后提交SQL批次，不主动重跑已成功脚本。
     * @param id 项目主键
     * @param input 脚本与目标数据库
     * @return 批次状态
     * @throws IOException 脚本预览失败
     */
    @PostMapping("/configs/{id}/sql-executions")
    public JsonResult<BatchView> execute(@PathVariable Long id,@RequestBody BatchInput input) throws IOException { return JsonResult.ok(scripts.submit(id,input)); }
    /**
     * 查询项目持久执行历史。
     * @param id 项目主键
     * @return 最近执行记录
     */
    @GetMapping("/configs/{id}/sql-executions")
    public JsonResult<List<ProjectSqlExecution>> history(@PathVariable Long id) { return JsonResult.ok(scripts.history(id)); }
    /**
     * 查询指定项目的批次明细。
     * @param id 项目主键
     * @param batchId 批次标识
     * @return 批次结果
     */
    @GetMapping("/configs/{id}/sql-executions/{batchId}")
    public JsonResult<BatchView> execution(@PathVariable Long id,@PathVariable String batchId) { return JsonResult.ok(scripts.batch(id,batchId)); }
    /**
     * 获取已生成的版本列表。
     * @param id 项目主键
     * @return 版本元数据
     */
    @GetMapping("/configs/{id}/releases")
    public JsonResult<List<ProjectRelease>> releases(@PathVariable Long id) { return JsonResult.ok(releases.list(id)); }
    /**
     * 将所选资源、脱敏配置与SQL仓库打成版本ZIP，不部署。
     * @param id 项目主键
     * @param input 版本与所选资源
     * @return 版本元数据
     * @throws IOException 打包失败
     */
    @PostMapping("/configs/{id}/releases")
    public JsonResult<ProjectRelease> release(@PathVariable Long id,@RequestBody ReleaseInput input) throws IOException { return JsonResult.ok(releases.create(id,input)); }
    /**
     * 下载经过摘要校验的版本ZIP，二进制响应不使用JSON外层。
     * @param id 项目主键
     * @param releaseId 版本主键
     * @return ZIP附件
     * @throws IOException 版本不可读
     */
    @GetMapping("/configs/{id}/releases/{releaseId}/download")
    public ResponseEntity<Resource> download(@PathVariable Long id,@PathVariable Long releaseId) throws IOException { return attachment(releases.download(id,releaseId),MediaType.parseMediaType("application/zip")); }
    /**
     * 删除项目版本制品及其版本记录。
     * @param id 所属项目主键
     * @param releaseId 待删除版本主键
     * @return 删除成功的统一响应
     * @throws IOException 制品文件操作失败
     * @throws IllegalArgumentException 版本不属于当前项目
     */
    @DeleteMapping("/configs/{id}/releases/{releaseId}")
    public JsonResult<Void> deleteRelease(@PathVariable Long id,@PathVariable Long releaseId) throws IOException {
        releases.delete(id,releaseId);
        return JsonResult.ok();
    }
    /**
     * 导入JSON或版本ZIP，按code合并，不执行SQL也不启动项目。
     * @param file 单个JSON或ZIP
     * @return 导入统计
     * @throws IOException 读取上传或解压失败
     */
    @PostMapping(value="/projects/import",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<ImportResult> importProject(@RequestParam MultipartFile file) throws IOException { return JsonResult.ok(releases.importFile(file)); }

    /**
     * 使用 JSON 新建一个项目，拒绝覆盖现有项目。
     * @param file 项目 JSON
     * @return 项目创建结果
     * @throws IOException 上传文件无法读取
     * @throws IllegalArgumentException 文件格式不支持或项目编码已存在
     */
    @PostMapping(value = "/projects/import/config", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<ImportResult> createFromJson(@RequestParam MultipartFile file) throws IOException {
        return JsonResult.ok(releases.createFromJson(file));
    }

    /**
     * 上传校验版本 ZIP，生成当前会话的发布预览。
     * @param file 版本 ZIP
     * @param session 当前浏览器会话
     * @return 目录、参数及 SQL 差异
     * @throws IOException 无法读取上传文件或创建暂存文件
     */
    @PostMapping(value = "/projects/import/previews", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<ImportPreview> previewImport(@RequestParam MultipartFile file, HttpSession session) throws IOException {
        return JsonResult.ok(releases.previewImport(file, session.getId()));
    }

    /**
     * 查看暂存包中的指定 SQL 脚本。
     * @param ticket 发布预览凭证
     * @param name 包内 SQL 文件名
     * @param session 当前浏览器会话
     * @return 脚本内容
     * @throws IOException 暂存文件不可读
     */
    @GetMapping("/projects/import/previews/{ticket}/scripts")
    public JsonResult<String> previewImportScript(@PathVariable String ticket, @RequestParam String name,
            HttpSession session) throws IOException {
        return JsonResult.ok(releases.previewImportScript(ticket, session.getId(), name));
    }

    /**
     * 确认暂存版本并登记配置和制品。
     * @param ticket 发布预览凭证
     * @param confirmation 确认的新参数值
     * @param session 当前浏览器会话
     * @return 发布统计及包内脚本编号
     * @throws IOException 暂存内容不可读或制品写入失败
     */
    @PostMapping("/projects/import/previews/{ticket}/confirm")
    public JsonResult<ImportResult> confirmImport(@PathVariable String ticket, @RequestBody ImportConfirmation confirmation,
            HttpSession session) throws IOException {
        return JsonResult.ok(releases.confirmImport(ticket, session.getId(), confirmation));
    }

    /**
     * 释放用户放弃的版本预览。
     * @param ticket 发布预览凭证
     * @param session 当前浏览器会话
     * @return 释放请求结果
     */
    @DeleteMapping("/projects/import/previews/{ticket}")
    public JsonResult<Void> discardImport(@PathVariable String ticket, HttpSession session) {
        releases.discardImport(ticket, session.getId());
        return JsonResult.ok();
    }
    private ResponseEntity<Resource> attachment(Path file,MediaType type) throws IOException {
        return ResponseEntity.ok().contentType(type).contentLength(java.nio.file.Files.size(file))
                .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(file.getFileName().toString(),StandardCharsets.UTF_8).build().toString())
                .cacheControl(CacheControl.noStore()).body(new FileSystemResource(file));
    }
}
