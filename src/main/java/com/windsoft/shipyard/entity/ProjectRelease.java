package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目版本 ZIP 制品及服务器文件的可下载关联
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "project_release", autoResultMap = true)
public class ProjectRelease extends ConsolePersistentRecord {
    private Long configId;
    private String version;
    private String fileName;
    private String sha256;
    private Long size;
    /** 以字符串输出雪花主键，避免浏览器精度丢失。 @return 精确主键 */
    @Override
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using = com.fasterxml.jackson.databind.ser.std.ToStringSerializer.class)
    public Long getId() { return super.getId(); }
}
