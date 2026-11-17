package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * @author xiesong
 * @date 2026-11-16
 * @description 服务器文件管理条目响应
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FileManagerEntry {

    private String name;
    private String path;
    private boolean directory;
    private long size;
    private long modifiedTime;
    private boolean readable;
    private boolean writable;
    private boolean editable;
}
