package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_work_directory 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_work_directory", autoResultMap = true)
public class ConsoleWorkDirectory extends ConsolePersistentRecord {
    private String settingsCode;
    private String javaRoot;
    private String pythonRoot;
}
