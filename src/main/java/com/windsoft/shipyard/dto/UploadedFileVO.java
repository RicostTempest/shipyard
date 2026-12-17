package com.windsoft.shipyard.dto;

import java.time.LocalDateTime;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 上传制品响应与页面展示数据
 */
@Data
public class UploadedFileVO {

    /** 上传制品主键。 */
    private Long id;

    /** 原始文件名。 */
    private String name;

    /** 文件大小，单位字节。 */
    private Long size;

    /** 制品存储路径。 */
    private String path;

    /** 上传时的媒体类型。 */
    private String contentType;

    private String gitBranch;
    private String gitCommit;
    private String buildSource;

    /** 部署配置主键。 */
    private Long configId;

    /** 上传时间。 */
    private LocalDateTime uploadTime;

    /** 格式化上传时间。 */
    private String uploadTimeText;

    /** 制品当前中文状态。 */
    private String status;

}
