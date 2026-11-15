package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.windsoft.shipyard.config.LongToLocalDateTimeTypeHandler;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * @author xiesong
 * @date 2025/11/13
 * @description 发布历史
 */
@TableName(value = "deploy_history", autoResultMap = true)
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DeployHistory {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField(value = "deploy_id")
    private String deployId;

    @TableField("file_id")
    private Long fileId;

    @TableField("config_id")
    private Long configId;

    @TableField("file_name")
    private String fileName;

    @TableField(value = "deploy_time", typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime deployTime;

    @TableField(value = "status")
    private String status;

    @TableField("error_message")
    private String errorMessage;

    @TableField("log_path")
    private String logPath;

    @TableField(value = "create_time", fill = FieldFill.INSERT, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime createTime;

    @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime updateTime;

    @TableField(exist = false)
    private UploadedFile file;

    @TableField(exist = false)
    private DeployConfig config;

    @TableField(exist = false)
    private String deployTimeText;

    @TableField(exist = false)
    private String statusText;

    @TableField(exist = false)
    private String reasonText;

    @TableField(exist = false)
    private String fileStatus;

    @TableField(exist = false)
    private String fileStatusText;

    public enum DeployStatus {
        /** 等待执行。 */
        PENDING,
        /** 发布执行中。 */
        IN_PROGRESS,
        /** 发布成功。 */
        SUCCESS,
        /** 发布失败。 */
        FAILED
    }
}
