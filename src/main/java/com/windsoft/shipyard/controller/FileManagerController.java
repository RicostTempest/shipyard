package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.FileManagerContent;
import com.windsoft.shipyard.dto.LogTailSnapshot;
import com.windsoft.shipyard.dto.FileManagerCreateRequest;
import com.windsoft.shipyard.dto.FileManagerEntry;
import com.windsoft.shipyard.dto.FileManagerRenameRequest;
import com.windsoft.shipyard.dto.FileManagerWriteRequest;
import com.windsoft.shipyard.service.FileManagerService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.validation.Valid;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-16
 * @description 服务器文件管理接口
 */
@RestController
@RequestMapping("/api/v2/file-manager")
@RequiredArgsConstructor
public class FileManagerController {

    private static final String TOKEN_HEADER = "X-File-Manager-Token";

    private final FileManagerService fileManagerService;

    @Value("${app.file-management.token:}")
    private String configuredToken;

    /**
     * 在服务器已有目录下创建空文件或子目录。
     * @param request 父目录、名称与类型
     * @param token 文件管理令牌
     * @return 新建条目
     */
    @PostMapping("/entries")
    public ResponseEntity<JsonResult<FileManagerEntry>> create(@Valid @RequestBody FileManagerCreateRequest request,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        return ResponseEntity.status(HttpStatus.CREATED).body(JsonResult.ok(fileManagerService.create(request.getPath(),request.getName(),request.isDirectory())));
    }

    /**
     * 查询服务器文件系统根目录。
     *
     * @param token 文件管理令牌
     * @return 根目录列表
     */
    @GetMapping("/roots")
    public JsonResult<List<FileManagerEntry>> roots(@RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        return JsonResult.ok(fileManagerService.listRoots());
    }

    /**
     * 查询目录内容。
     *
     * @param path 目录绝对路径
     * @param token 文件管理令牌
     * @return 目录条目列表
     */
    @GetMapping("/entries")
    public JsonResult<List<FileManagerEntry>> entries(@RequestParam(required = false) String path,
                                                      @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        return JsonResult.ok(fileManagerService.list(path));
    }

    /**
     * 读取日志末尾 100 行；沿用文件管理登录与令牌校验。
     * @param path 日志绝对路径
     * @param token 文件管理令牌
     * @return 有界日志快照
     */
    @GetMapping("/tail")
    public JsonResult<LogTailSnapshot> tail(@RequestParam String path,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        return JsonResult.ok(fileManagerService.tail(path));
    }

    /**
     * 读取 UTF-8 文本文件。
     *
     * @param path 文件绝对路径
     * @param token 文件管理令牌
     * @return 文本文件内容
     */
    @GetMapping("/content")
    public JsonResult<FileManagerContent> content(@RequestParam String path,
                                                  @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        return JsonResult.ok(fileManagerService.readText(path));
    }

    /**
     * 保存 UTF-8 文本文件。
     *
     * @param request 文件路径和内容
     * @param token 文件管理令牌
     * @return 空成功响应
     */
    @PutMapping("/content")
    public JsonResult<Void> saveContent(@Valid @RequestBody FileManagerWriteRequest request,
                                        @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        fileManagerService.writeText(request.getPath(), request.getContent());
        return JsonResult.ok();
    }

    /**
     * 上传文件到当前目录。
     *
     * @param path 目标目录绝对路径
     * @param file 上传文件
     * @param token 文件管理令牌
     * @return 新文件条目
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JsonResult<FileManagerEntry>> upload(@RequestParam String path,
                                                               @RequestParam("file") MultipartFile file,
                                                               @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        return ResponseEntity.status(HttpStatus.CREATED).body(JsonResult.ok(fileManagerService.upload(path, file)));
    }

    /**
     * 下载服务器文件。
     *
     * @param path 文件绝对路径
     * @param token 文件管理令牌
     * @return 文件资源响应
     */
    @GetMapping("/download")
    public ResponseEntity<Resource> download(@RequestParam String path,
                                             @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        Resource resource = fileManagerService.download(path);
        String fileName = resource.getFilename() == null ? "download" : resource.getFilename();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(fileName, StandardCharsets.UTF_8).build());
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        return ResponseEntity.ok().headers(headers).body(resource);
    }

    /**
     * 重命名文件或目录。
     *
     * @param request 原路径和新名称
     * @param token 文件管理令牌
     * @return 重命名后的条目
     */
    @PostMapping("/rename")
    public JsonResult<FileManagerEntry> rename(@Valid @RequestBody FileManagerRenameRequest request,
                                               @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        return JsonResult.ok(fileManagerService.rename(request.getPath(), request.getNewName()));
    }

    /**
     * 删除文件或空目录。
     *
     * @param path 待删除路径
     * @param token 文件管理令牌
     * @return 空成功响应
     */
    @DeleteMapping("/entry")
    public JsonResult<Void> delete(@RequestParam String path,
                                   @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        fileManagerService.delete(path);
        return JsonResult.ok();
    }

    private void checkToken(String providedToken) {
        if (com.windsoft.shipyard.service.ConsoleIdentity.signedIn()) { return; }
        String expected = configuredToken == null ? "" : configuredToken.trim();
        if (expected.isEmpty()) {
            return;
        }
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = providedToken == null ? new byte[0] : providedToken.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "文件管理令牌无效");
        }
    }
}
