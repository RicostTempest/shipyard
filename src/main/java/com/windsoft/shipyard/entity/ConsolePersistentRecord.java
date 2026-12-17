package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Data;
import com.baomidou.mybatisplus.annotation.TableField;
import com.windsoft.shipyard.config.LongToLocalDateTimeTypeHandler;
import java.time.LocalDateTime;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 控制台关系表的雪花主键及统一创建更新时间
 */
@Data
public abstract class ConsolePersistentRecord {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    @TableField(typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime createTime;
    @TableField(typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime updateTime;
}
