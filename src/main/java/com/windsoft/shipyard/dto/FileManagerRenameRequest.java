package com.windsoft.shipyard.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;

/**
 * @author xiesong
 * @date 2026-11-16
 * @description 服务器文件重命名请求
 */
@Data
public class FileManagerRenameRequest {

    @NotBlank(message = "原文件路径不能为空")
    private String path;

    @NotBlank(message = "新文件名不能为空")
    private String newName;
}
