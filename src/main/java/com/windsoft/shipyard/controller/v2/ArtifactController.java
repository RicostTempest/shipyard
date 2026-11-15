package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ApiModelMapper;
import com.windsoft.shipyard.dto.UploadedFileVO;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.exception.ResourceNotFoundException;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.UploadedFileService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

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
     * 上传制品并使用指定配置或文件名匹配配置。
     *
     * @param file 上传制品
     * @param configId 可选部署配置主键
     * @return HTTP 201 与已保存制品
     */
    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JsonResult<UploadedFileVO>> upload(@RequestParam("file") MultipartFile file,
                                                            @RequestParam(required = false) Long configId) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(JsonResult.ok(ApiModelMapper.file(fileService.saveFile(file, configId))));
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
