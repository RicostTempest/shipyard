package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description console_storage_migration 的类型化持久化实体
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "console_storage_migration", autoResultMap = true)
public class ConsoleStorageMigrationRecord extends ConsolePersistentRecord {
    private String migrationCode;
    private String sourceFingerprint;
    private Integer sourceFileCount;
    private Integer importedRowCount;
}
