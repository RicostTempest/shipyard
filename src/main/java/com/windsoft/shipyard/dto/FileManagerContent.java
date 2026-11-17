package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * @author xiesong
 * @date 2026-11-16
 * @description 服务器文本文件内容响应
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FileManagerContent {

    private String name;
    private String path;
    private long size;
    private String content;
}
