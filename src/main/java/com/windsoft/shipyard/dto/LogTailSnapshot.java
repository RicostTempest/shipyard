package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 有界日志末尾快照，供文件与容器日志实时预览共用
 */
@Data
@AllArgsConstructor
public class LogTailSnapshot {
    private String name;
    private String path;
    private String source;
    private String content;
    private boolean truncated;
    private long checkedAt;
}
