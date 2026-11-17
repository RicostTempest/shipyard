package com.windsoft.shipyard.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;

/**
 * @author xiesong
 * @date 2026-11-16
 * @description 服务器文本文件保存请求
 */
@Data
public class FileManagerWriteRequest {

    @NotBlank(message = "文件路径不能为空")
    private String path;

    @NotNull(message = "文件内容不能为空")
    private String content;
}
