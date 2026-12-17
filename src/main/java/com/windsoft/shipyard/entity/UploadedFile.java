package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.windsoft.shipyard.config.LongToLocalDateTimeTypeHandler;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;

import javax.validation.constraints.NotBlank;
import java.time.LocalDateTime;

/**
 * @author xiesong
 * @date 2025/11/13
 * @description 文件上传实体
 */
@TableName(value = "uploaded_file", autoResultMap = true)
@Data
@NoArgsConstructor
@AllArgsConstructor
public class UploadedFile {

    @TableId(type = IdType.AUTO)
    private Long id;

    @NotBlank(message = "文件名不能为空")
    @TableField("name")
    private String name;

    @TableField("size")
    private long size;

    @NotBlank(message = "文件路径不能为空")
    @TableField("path")
    private String path;

    @TableField("content_type")
    private String contentType;

    private String gitBranch;
    private String gitCommit;
    private String buildSource;

    @TableField("config_id")
    private Long configId;

    @TableField(value = "upload_time", fill = FieldFill.INSERT, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime uploadTime;

    @TableField(value = "status")
    private String status;

    @TableField(value = "create_time", fill = FieldFill.INSERT, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime createTime;

    @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime updateTime;

    @TableField(exist = false)
    private DeployConfig config;

    @TableField(exist = false)
    private String uploadTimeText;

    @Getter
    @AllArgsConstructor
    public enum FileStatus {
        /** 已上传且尚未部署。 */
        UN_DEPLOYED("未部署"),
        /** 已经部署。 */
        DEPLOYED("已部署"),
        /** 制品文件已清理。 */
        DELETED("已删除");

        private final String value;

        public static boolean isDeleted(String status) {
            return matches(status, DELETED);
        }

        public static String normalizeDisplay(String status) {
            if (matches(status, UN_DEPLOYED)) {
                return UN_DEPLOYED.getValue();
            }
            if (matches(status, DEPLOYED)) {
                return DEPLOYED.getValue();
            }
            if (matches(status, DELETED)) {
                return DELETED.getValue();
            }
            return status == null || status.trim().isEmpty() ? "未知状态" : status;
        }

        private static boolean matches(String status, FileStatus fileStatus) {
            if (status == null) {
                return false;
            }
            return fileStatus.getValue().equals(status)
                    || ("鏈儴缃?".equals(status) && fileStatus == UN_DEPLOYED)
                    || ("宸查儴缃?".equals(status) && fileStatus == DEPLOYED)
                    || ("宸插垹闄?".equals(status) && fileStatus == DELETED);
        }
    }
}
