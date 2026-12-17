package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.DatabaseModels.*;
import com.windsoft.shipyard.dto.FileManagerEntry;
import com.windsoft.shipyard.service.DatabaseConnectionService.Definition;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 异步 JDBC SQL 执行、服务器脚本快照验证、结果限额及尽力取消
 */
@Service
public class DatabaseExecutionService {
    private static final int MAX_BYTES = 2 * 1024 * 1024, MAX_RESULT_CHARS = 2 * 1024 * 1024;
    private final DatabaseConnectionService connections;
    private final FileManagerService files;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "database-executor"); t.setDaemon(true); return t; });
    private final ExecutorService canceller = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "database-cancel"); t.setDaemon(true); return t; });
    private final LinkedHashMap<String, Job> jobs = new LinkedHashMap<>();
    private final AtomicBoolean occupied = new AtomicBoolean();

    /** 创建执行服务。
     * @param connections 独立连接管理
     * @param files 现有服务器文件浏览能力
     */
    public DatabaseExecutionService(DatabaseConnectionService connections, FileManagerService files) { this.connections = connections; this.files = files; }

    /** 浏览服务器目录，仅显示目录和 SQL 文件。
     * @param path 服务器目录，空值列出根目录
     * @return 可浏览条目
     */
    public List<FileManagerEntry> browse(String path) {
        List<FileManagerEntry> result = new ArrayList<>();
        for (FileManagerEntry entry : path == null || path.trim().isEmpty() ? files.listRoots() : files.list(path)) {
            if (entry.isDirectory() || entry.getName().toLowerCase(Locale.ROOT).endsWith(".sql")) result.add(entry);
        }
        return result;
    }

    /** 获取 UTF-8 SQL 文件快照与内容摘要，不执行内容。
     * @param path 当前服务器文件路径
     * @return 内容与 SHA-256
     * @throws IllegalArgumentException 文件不是 SQL、太大、不可读或编码错误
     */
    public ScriptPreview preview(String path) {
        try {
            if (path == null || !path.toLowerCase(Locale.ROOT).endsWith(".sql")) throw new IllegalArgumentException("请选择服务器上的 .sql 文件");
            Path file = Paths.get(path).toRealPath();
            if (!Files.isRegularFile(file) || !Files.isReadable(file)) throw new IllegalArgumentException("脚本不是可读的普通文件");
            if (Files.size(file) > MAX_BYTES) throw new IllegalArgumentException("脚本最大为 2 MiB，请拆分后执行");
            byte[] data;
            try (InputStream stream = Files.newInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = stream.read(buffer)) != -1) { if (out.size() + count > MAX_BYTES) throw new IllegalArgumentException("脚本超过 2 MiB"); out.write(buffer, 0, count); }
                data = out.toByteArray();
            }
            String content = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
            ScriptPreview result = new ScriptPreview(); result.setPath(file.toString()); result.setName(file.getFileName().toString()); result.setBytes(data.length); result.setContent(content);
            result.setHash(Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data))); return result;
        } catch (IOException | InvalidPathException exception) { throw new IllegalArgumentException("无法读取 SQL 文件，请检查路径、权限及 UTF-8 编码", exception); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException("无法计算脚本摘要", exception); }
    }

    /** 提交一批 SQL，只有显式确认后才进入执行器。
     * @param input 执行选项
     * @return 异步任务快照
     * @throws IllegalArgumentException 参数无效或脚本在预览后被修改
     * @throws ResponseStatusException 已有 SQL 执行任务
     */
    public synchronized ExecutionView submit(ExecuteInput input) {
        if (input == null || !input.isConfirmed()) throw new IllegalArgumentException("执行 SQL 前需要明确确认目标数据库");
        if (input.getTimeoutSeconds() < 1 || input.getTimeoutSeconds() > 300 || input.getMaxRows() < 1 || input.getMaxRows() > 5000) throw new IllegalArgumentException("超时范围 1–300 秒，结果行数范围 1–5000");
        Definition definition = connections.definition(input.getConnectionId());
        if (input.getDatabase() != null && !input.getDatabase().isEmpty()) definition = connections.targetDatabase(definition, input.getDatabase());
        String sql = input.getSql(); String source = "SQL 编辑器";
        if (input.getScriptPath() != null && !input.getScriptPath().trim().isEmpty()) {
            if (sql != null && !sql.trim().isEmpty()) throw new IllegalArgumentException("服务器脚本与编辑器 SQL 只能二选一");
            ScriptPreview script = preview(input.getScriptPath());
            if (input.getScriptHash() == null || !MessageDigest.isEqual(script.getHash().getBytes(StandardCharsets.UTF_8), input.getScriptHash().getBytes(StandardCharsets.UTF_8))) throw new IllegalArgumentException("服务器脚本已经变化，请重新选择并预览后执行");
            sql = script.getContent(); source = script.getName();
        }
        List<String> statements = SqlScriptSplitter.split(sql, definition.getType());
        if (input.isTransaction()) {
            for (String statement : statements) if (!transactionalDml(statement)) throw new IllegalArgumentException("事务批次仅允许 SELECT / INSERT / UPDATE / DELETE 等普通 DML；DDL、过程及事务控制请关闭事务执行");
        }
        if (!occupied.compareAndSet(false, true)) throw new ResponseStatusException(HttpStatus.CONFLICT, "已有 SQL 任务执行中，请等待或取消后再试");
        prune(); Job job = new Job(); job.definition = definition; job.statements = statements;
        job.maxRows = input.getMaxRows(); job.timeout = input.getTimeoutSeconds(); job.transaction = input.isTransaction();
        job.view.setId(UUID.randomUUID().toString()); job.view.setConnectionId(definition.getId()); job.view.setConnectionName(definition.getName()); job.view.setSource(source); job.view.setSchema(input.getSchema());
        job.view.setDatabase("MYSQL".equals(definition.getType()) && input.getSchema() != null && !input.getSchema().isEmpty() ? input.getSchema() : definition.getDatabase());
        job.view.setCreatedAt(System.currentTimeMillis()); job.view.setTotalStatements(statements.size()); job.view.setTransactionState(job.transaction ? "PENDING" : "AUTOCOMMIT");
        job.view.getWarnings().add("SQL 使用目标数据库账号权限执行；自动提交模式下，失败或取消不会撤销已完成语句。MySQL / Oracle DDL 可能隐式提交。");
        jobs.put(job.view.getId(), job);
        try { worker.submit(() -> run(job)); } catch (RejectedExecutionException exception) { jobs.remove(job.view.getId()); occupied.set(false); throw new IllegalStateException("SQL 执行器已关闭", exception); }
        return snapshot(job);
    }

    /** 获取进度与结果，完成后保留最近 30 分钟。
     * @param id 任务标识
     * @return 不含数据库凭据的任务快照
     * @throws IllegalArgumentException 任务已过期或不存在
     */
    public synchronized ExecutionView get(String id) { prune(); return snapshot(require(id)); }

    /** 申请取消任务，驱动取消为尽力操作，不能撤销已经自动提交的 SQL。
     * @param id 任务标识
     * @return 当前任务快照
     */
    public synchronized ExecutionView cancel(String id) {
        Job job = require(id);
        synchronized (job) {
            if (job.view.getFinishedAt() != 0) return snapshot(job);
            job.cancelled.set(true); job.view.setCancelRequested(true);
        }
        Statement statement = job.current;
        if (statement != null) canceller.submit(() -> { try { statement.cancel(); } catch (SQLException ignored) { /* 驱动可能已关闭语句。 */ } });
        return snapshot(job);
    }

    /** 关闭后台执行线程。
     */
    @PreDestroy
    public void shutdown() {
        synchronized (this) { for (Job job : jobs.values()) { job.cancelled.set(true); Statement statement = job.current; if (statement != null) { try { statement.cancel(); } catch (SQLException ignored) { } } } }
        worker.shutdownNow(); canceller.shutdownNow();
    }

    private void run(Job job) {
        synchronized (job) { job.view.setState("RUNNING"); job.view.setStartedAt(System.currentTimeMillis()); }
        boolean committed = false, commitStarted = false;
        try (Connection connection = connections.open(job.definition)) {
            connections.applySchema(connection, job.definition, job.view.getSchema());
            connection.setAutoCommit(!job.transaction);
            try {
                if (job.transaction) synchronized (job) { job.view.setTransactionState("ACTIVE"); }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(job.timeout); int remainingChars = MAX_RESULT_CHARS;
                for (int i = 0; i < job.statements.size(); i++) {
                    if (job.cancelled.get()) throw new SQLTimeoutException("任务已取消");
                    long seconds = TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime()); if (seconds < 0) throw new SQLTimeoutException("SQL 批次执行超时");
                    StatementResult result = new StatementResult(); result.setIndex(i + 1); result.setSql(job.statements.get(i)); long start = System.nanoTime();
                    try (Statement statement = connection.createStatement()) {
                        job.current = statement; statement.setQueryTimeout((int) Math.max(1, seconds)); statement.setMaxRows(job.maxRows + 1);
                        if (job.cancelled.get()) throw new SQLTimeoutException("任务已取消");
                        boolean rows = statement.execute(job.statements.get(i));
                        if (rows) { try (ResultSet rs = statement.getResultSet()) { remainingChars = readResult(rs, result, job.maxRows, remainingChars, job); } }
                        else result.setAffectedRows(statement.getUpdateCount());
                        SQLWarning warning = statement.getWarnings(); if (warning != null) synchronized (job) { if (job.view.getWarnings().size() < 20) job.view.getWarnings().add(connections.safeError(job.definition, warning)); }
                    } catch (SQLException exception) {
                        result.setError(connections.safeError(job.definition, exception)); result.setSqlState(exception.getSQLState()); result.setErrorCode(exception.getErrorCode());
                        throw exception;
                    } finally {
                        job.current = null; result.setDurationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                        synchronized (job) { job.view.getResults().add(result); job.view.setCompletedStatements(job.view.getResults().size()); }
                    }
                }
                if (job.cancelled.get()) throw new SQLTimeoutException("任务已取消");
                if (job.transaction) { commitStarted = true; connection.commit(); committed = true; synchronized (job) { job.view.setTransactionState("COMMITTED"); } }
                synchronized (job) { job.view.setState("SUCCESS"); }
            } catch (SQLException | RuntimeException exception) {
                if (job.transaction && !committed && commitStarted) { synchronized (job) { job.view.setTransactionState("UNKNOWN"); job.view.getWarnings().add("提交确认失败，数据库可能已提交；请核查目标数据，不要直接重试。"); } }
                else if (job.transaction && !committed) {
                    try { connection.rollback(); synchronized (job) { job.view.setTransactionState("ROLLED_BACK"); } }
                    catch (SQLException rollbackError) { synchronized (job) { job.view.setTransactionState("UNKNOWN"); job.view.getWarnings().add("回滚结果无法确认，请到数据库核查，不要直接重复执行。"); } }
                }
                throw exception;
            }
        } catch (SQLException exception) {
            synchronized (job) { job.view.setState(job.cancelled.get() ? "CANCELLED" : "FAILED"); job.view.setError(connections.safeError(job.definition, exception)); }
        } catch (RuntimeException exception) {
            synchronized (job) { job.view.setState("FAILED"); job.view.setError("执行异常，已停止后续语句，请检查数据库状态。"); }
        } finally { synchronized (job) { occupied.set(false); job.view.setFinishedAt(System.currentTimeMillis()); } }
    }

    private int readResult(ResultSet rs, StatementResult result, int maxRows, int remaining, Job job) throws SQLException {
        ResultSetMetaData metadata = rs.getMetaData(); int count = metadata.getColumnCount();
        if (count > 256) throw new SQLException("结果超过 256 列，请缩小查询范围");
        for (int c = 1; c <= count; c++) { result.getColumns().add(metadata.getColumnLabel(c)); result.getColumnTypes().add(metadata.getColumnTypeName(c)); }
        if (metadata.getColumnCount() == 0) return remaining;
        while (rs.next()) {
            if (job.cancelled.get()) throw new SQLTimeoutException("任务已取消");
            if (result.getRows().size() >= maxRows || remaining <= 0) { result.setTruncated(true); break; }
            List<Object> row = new ArrayList<>();
            for (int c = 1; c <= count; c++) {
                Object cell; int type = metadata.getColumnType(c);
                if (type == Types.BLOB || type == Types.BINARY || type == Types.VARBINARY || type == Types.LONGVARBINARY) {
                    try (InputStream stream = rs.getBinaryStream(c)) { cell = stream == null ? null : "[二进制数据]"; } catch (IOException exception) { throw new SQLException("二进制字段读取失败", exception); }
                }
                else {
                    String value;
                    boolean textType = type == Types.CHAR || type == Types.VARCHAR || type == Types.LONGVARCHAR || type == Types.NCHAR || type == Types.NVARCHAR || type == Types.LONGNVARCHAR || type == Types.CLOB || type == Types.NCLOB;
                    if (!textType) { value = rs.getString(c); if (value != null && value.length() > 4096) { value = value.substring(0, 4096) + "…"; result.setCellTruncated(true); } }
                    else try (Reader reader = rs.getCharacterStream(c)) {
                        if (reader == null) value = null;
                        else { char[] buffer = new char[4097]; int total = 0, n; while (total < buffer.length && (n = reader.read(buffer, total, buffer.length - total)) != -1) total += n; value = new String(buffer, 0, Math.min(total, 4096)); if (total > 4096) { result.setCellTruncated(true); value += "…"; } }
                    } catch (IOException exception) { throw new SQLException("结果字段读取失败", exception); }
                    cell = value;
                }
                int length = cell == null ? 4 : cell.toString().length();
                if (length > remaining) { result.setTruncated(true); return 0; }
                row.add(cell); remaining -= length;
            }
            result.getRows().add(row);
        }
        return remaining;
    }
    private boolean transactionalDml(String sql) {
        String normalized = sql.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)--[^\\n]*|#[^\\n]*", " ").trim().toUpperCase(Locale.ROOT);
        return normalized.matches("(?s)^(SELECT|INSERT|UPDATE|DELETE|MERGE|VALUES)\\b.*") && !normalized.matches("(?s).*\\b(FOR\\s+UPDATE|INTO\\s+(OUTFILE|DUMPFILE))\\b.*");
    }
    private Job require(String id) { Job job = jobs.get(id); if (job == null) throw new IllegalArgumentException("SQL 任务不存在或已过期"); return job; }
    private void prune() {
        long cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(30);
        jobs.values().removeIf(job -> job.view.getFinishedAt() != 0 && job.view.getFinishedAt() < cutoff);
        while (jobs.size() >= 10) { Iterator<Job> iterator = jobs.values().iterator(); if (!iterator.hasNext()) break; Job first = iterator.next(); if (first.view.getFinishedAt() == 0) break; iterator.remove(); }
    }
    private ExecutionView snapshot(Job job) {
        synchronized (job) {
            ExecutionView v = new ExecutionView(); ExecutionView s = job.view;
            v.setDatabase(s.getDatabase()); v.setSchema(s.getSchema()); v.setId(s.getId()); v.setConnectionId(s.getConnectionId()); v.setConnectionName(s.getConnectionName()); v.setSource(s.getSource()); v.setState(s.getState()); v.setError(s.getError()); v.setTransactionState(s.getTransactionState());
            v.setCreatedAt(s.getCreatedAt()); v.setStartedAt(s.getStartedAt()); v.setFinishedAt(s.getFinishedAt()); v.setTotalStatements(s.getTotalStatements()); v.setCompletedStatements(s.getCompletedStatements()); v.setCancelRequested(s.isCancelRequested());
            v.setWarnings(new ArrayList<>(s.getWarnings())); v.setResults(new ArrayList<>(s.getResults())); return v;
        }
    }
    private static class Job {
        private final ExecutionView view = new ExecutionView(); private final AtomicBoolean cancelled = new AtomicBoolean();
        private Definition definition; private List<String> statements; private volatile Statement current; private int maxRows, timeout; private boolean transaction;
    }
}
