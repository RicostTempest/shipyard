package com.windsoft.shipyard.dto;

import java.util.*;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 数据库连接、服务器脚本与异步 SQL 执行的数据契约
 */
public final class DatabaseModels {
    private DatabaseModels() { }
    /** 连接编辑输入，空密码保留已保存密码；clearPassword 显式清空。 */
    @Data
    public static class ConnectionInput {
        private String name, type = "MYSQL", host = "127.0.0.1", database, username, password;
        private int port = 3306;
        private String oracleMode = "SERVICE", sslMode = "PREFERRED";
        private boolean clearPassword;
    }
    /** 不含密码与密文的连接列表。 */
    @Data
    public static class ConnectionView {
        private String id, name, type, host, database, username, oracleMode, sslMode;
        private int port;
        private boolean passwordSet;
    }
    /** 单次 SQL 执行输入，服务器脚本必须使用预览时的摘要。 */
    @Data
    public static class ExecuteInput {
        private String connectionId, database, schema, sql, scriptPath, scriptHash;
        private boolean confirmed, transaction;
        private int maxRows = 500, timeoutSeconds = 60;
    }
    /** PostgreSQL 数据源账号可连接的数据库，不包含模板库。 */
    @Data
    public static class DatabaseView {
        private List<String> databases = new ArrayList<>();
        private String defaultDatabase;
    }
    /** 指定连接可选择的 Schema；MySQL 使用 catalog/database。 */
    @Data
    public static class SchemaView {
        private List<String> schemas = new ArrayList<>();
        private String defaultSchema, database;
    }
    /** 服务器脚本快照。 */
    @Data
    public static class ScriptPreview {
        private String path, name, content, hash;
        private long bytes;
    }
    /** 按语句返回结果，列按位置对应，允许重复列名。 */
    @Data
    public static class StatementResult {
        private int index;
        private String sql, error, sqlState;
        private int errorCode;
        private long durationMs, affectedRows = -1;
        private boolean truncated, cellTruncated;
        private List<String> columns = new ArrayList<>(), columnTypes = new ArrayList<>();
        private List<List<Object>> rows = new ArrayList<>();
    }
    /** 进程内异步执行快照，不落盘 SQL 和结果。 */
    @Data
    public static class ExecutionView {
        private String id, connectionId, connectionName, database, schema, source, state = "PENDING", error, transactionState;
        private long createdAt, startedAt, finishedAt;
        private int totalStatements, completedStatements;
        private boolean cancelRequested;
        private List<StatementResult> results = new ArrayList<>();
        private List<String> warnings = new ArrayList<>();
    }
}
