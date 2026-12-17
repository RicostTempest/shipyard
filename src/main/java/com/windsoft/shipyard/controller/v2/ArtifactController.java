package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ApiModelMapper;
import com.windsoft.shipyard.dto.ArtifactBuildSource;
import com.windsoft.shipyard.dto.UploadedFileVO;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.exception.ResourceNotFoundException;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.UploadedFileService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 制品上传、前端配置绑定与删除接口
 */
@RestController
@RequestMapping("/api/v2")
@RequiredArgsConstructor
public class ArtifactController {

    private final UploadedFileService fileService;
    private final DeployConfigService configService;

    /**
     * 查询有效部署资源，与项目应用作为同级内容展示。
     * @return 按上传时间倒序的部署资源
     */
    @GetMapping("/files")
    public JsonResult<List<UploadedFileVO>> list() {
        return JsonResult.ok(fileService.getAllFiles().stream().map(ApiModelMapper::file).collect(Collectors.toList()));
    }

    /**
     * 上传制品并使用指定配置或文件名匹配配置。
     *
     * @param file 上传制品
     * @param configId 可选部署配置主键
     * @param gitBranch 人工填写的打包分支，可省略
     * @return HTTP 201 与已保存制品
     */
    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JsonResult<UploadedFileVO>> upload(@RequestParam("file") MultipartFile file,
                                                            @RequestParam(required = false) Long configId,
                                                            @RequestParam(required = false) String gitBranch) {
        UploadedFile saved = gitBranch == null ? fileService.saveFile(file, configId)
                : fileService.saveFile(file, configId, gitBranch, null, ArtifactBuildSource.MANUAL);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(JsonResult.ok(ApiModelMapper.file(saved)));
    }

    /**
     * 使用人工可读配置编码上传前端制品。
     *
     * @param file 前端 ZIP 制品
     * @param deployConfigCode 前端部署配置编码
     * @return HTTP 201 与已保存制品
     */
    @PostMapping(value = "/frontend/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JsonResult<UploadedFileVO>> uploadFrontend(@RequestParam("file") MultipartFile file,
                                                                    @RequestParam String deployConfigCode) {
        DeployConfig config = configService.requireFrontendConfig(deployConfigCode);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(JsonResult.ok(ApiModelMapper.file(fileService.saveFile(file, config.getId()))));
    }

    /**
     * 按上传记录下载部署资源，以原始文件名返回二进制附件。
     *
     * @param id 上传制品主键
     * @return 可由浏览器直接保存的文件流
     * @throws ResourceNotFoundException 制品已删除、文件不可读或路径包含符号链接时抛出
     */
    @GetMapping("/files/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable Long id) {
        UploadedFile file = fileService.getFileById(id)
                .filter(record -> !UploadedFile.FileStatus.isDeleted(record.getStatus()))
                .orElseThrow(() -> new ResourceNotFoundException("上传制品不存在"));
        Path path = Paths.get(file.getPath()).toAbsolutePath().normalize();
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                throw new ResourceNotFoundException("资源文件不可用");
            }
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(path)) {
            throw new ResourceNotFoundException("资源文件不可用");
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.getName(), StandardCharsets.UTF_8).build().toString())
                .body(new FileSystemResource(path));
    }

    /**
     * 删除上传制品及其存储文件。
     *
     * @param id 上传制品主键
     * @return 无数据成功响应
     * @throws ResourceNotFoundException 制品不存在时抛出
     */
    @DeleteMapping("/files/{id}")
    public JsonResult<Void> delete(@PathVariable Long id) {
        fileService.getFileById(id).orElseThrow(() -> new ResourceNotFoundException("上传制品不存在"));
        fileService.deleteFile(id);
        return JsonResult.ok();
    }
}
