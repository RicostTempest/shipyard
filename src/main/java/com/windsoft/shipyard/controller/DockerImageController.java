package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.service.DockerImageService;
import com.windsoft.shipyard.service.PythonBaseImageService;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 查询、导入和删除服务器 Docker 镜像
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/docker-images")
public class DockerImageController {
    private final DockerImageService images;
    private final PythonBaseImageService transfers;

    /** 查询当前服务器 Docker 镜像。
     * @return 本地镜像及标签列表
     */
    @GetMapping
    public JsonResult<List<DockerImageService.Image>> list() { return JsonResult.ok(images.list()); }

    /** 将 Docker save 归档交给后台导入。
     * @param file 镜像归档文件
     * @return 已接受的导入任务
     * @throws IOException 无法暂存归档
     */
    @PostMapping(value = "/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public JsonResult<Map<String, Object>> upload(@RequestParam("file") MultipartFile file) throws IOException {
        return JsonResult.ok(transfers.startImageImport(file));
    }

    /**
     * 流式接收镜像归档，仅写入一份暂存文件。
     * @param filename 用户选择的 Docker save 归档名称
     * @param request 原始镜像字节流及声明大小
     * @return 已接受的导入任务
     * @throws IOException 上传中断或归档暂存失败
     */
    @PostMapping(value = "/imports", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public JsonResult<Map<String, Object>> uploadStream(@RequestParam String filename,
            javax.servlet.http.HttpServletRequest request) throws IOException {
        return JsonResult.ok(transfers.startImageImport(filename, request.getContentLengthLong(), request.getInputStream()));
    }

    /** 查询最近的通用镜像导入任务。
     * @return 最新任务在前的任务状态列表
     */
    @GetMapping("/imports")
    public JsonResult<List<Map<String, Object>>> imports() { return JsonResult.ok(transfers.listImageImports()); }

    /** 按已确认的镜像标识删除标签或未打标签的镜像。
     * @param request 镜像引用和确认时的镜像 ID
     * @return 删除成功的标准响应
     */
    @PostMapping("/remove")
    public JsonResult<Void> remove(@RequestBody RemoveRequest request) {
        images.remove(request.getReference(), request.getId());
        return JsonResult.ok();
    }

    /** 镜像删除请求。 */
    @Getter
    @Setter
    public static class RemoveRequest {
        private String reference;
        private String id;
    }
}
