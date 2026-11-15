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
 * @date 2026-07-25
 * @description 可持久化查询的异步部署任务记录
 */
@TableName(value = "deployment_task", autoResultMap = true)
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DeploymentTask {

    @TableId(value = "task_id", type = IdType.INPUT)
    private String taskId;

    @TableField("file_id")
    private Long fileId;

    @TableField("config_id")
    private Long configId;

    @TableField("file_name")
    private String fileName;

    @TableField("state")
    private String state;

    @TableField("progress")
    private int progress;

    @TableField("message")
    private String message;

    @TableField("error")
    private String error;

    @TableField("deployment_id")
    private Long deploymentId;

    @TableField(value = "create_time", fill = FieldFill.INSERT, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime createTime;

    @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime updateTime;

    @TableField(value = "finish_time", typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime finishTime;
}
