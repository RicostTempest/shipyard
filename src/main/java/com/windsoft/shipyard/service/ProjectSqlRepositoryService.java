package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.DatabaseModels.*;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.*;
import com.windsoft.shipyard.entity.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import javax.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目 SQL 文件仓库、分数据库执行台账和串行异步批次编排
 */
@Service
@Slf4j
public class ProjectSqlRepositoryService {
    private final ProjectSqlScriptRecordService scripts;
    private final ProjectSqlExecutionRecordService records;
    private final DeployConfigService configs;
    private final ProjectResourceStorage storage;
    private final DatabaseConnectionService connections;
    private final DatabaseExecutionService executor;
    private final TransactionTemplate transaction;
    private final Set<Long> active = ConcurrentHashMap.newKeySet();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "project-sql-batches"); t.setDaemon(true); return t;
    });

    /**
     * 创建 SQL 仓库服务，复用已配置数据库和现有受限 SQL 执行器。
     * @param scripts 文件元数据
     * @param records 持久执行记录
     * @param configs 项目配置
     * @param storage 项目资源目录
     * @param connections 已保存数据库连接
     * @param executor 现有 SQL 执行器
     * @param transaction 平台数据库事务
     */
    public ProjectSqlRepositoryService(ProjectSqlScriptRecordService scripts, ProjectSqlExecutionRecordService records,
            DeployConfigService configs, ProjectResourceStorage storage, DatabaseConnectionService connections,
            DatabaseExecutionService executor, TransactionTemplate transaction) {
        this.scripts=scripts; this.records=records; this.configs=configs; this.storage=storage;
        this.connections=connections; this.executor=executor; this.transaction=transaction;
    }

    /**
     * 上传不可变 UTF-8 SQL，同名同摘要幂等，同名不同正文拒绝覆盖执行历史。
     * @param configId 所属项目
     * @param file SQL 文件，最多 2 MiB
     * @return 已登记文件
     * @throws IOException 文件读取或保存失败
     */
    public synchronized ProjectSqlScript upload(Long configId, MultipartFile file) throws IOException {
        return store(configId,file,false);
    }

    /**
     * 删除当前服务中没有执行记录的 SQL 文件及其登记信息。
     * @param configId 所属服务主键
     * @param scriptId 待删除的脚本主键
     * @throws IOException 脚本暂存失败
     * @throws IllegalArgumentException 服务有活动批次、脚本归属不符、路径不安全或已有执行记录
     * @throws IllegalStateException 脚本登记信息删除失败
     */
    public synchronized void delete(Long configId, Long scriptId) throws IOException {
        if (active.contains(configId)) {
            throw new IllegalArgumentException("此服务有待执行或正在执行的 SQL 批次，请在批次结束后重试");
        }
        DeployConfig config = configs.requireConfig(configId);
        ProjectSqlScript script = require(configId, scriptId);
        Path file = storage.file("db/lib", config.getCode(), script.getFileName());
        Path backup = file.resolveSibling(".deleted-sql-" + UUID.randomUUID() + ".tmp");
        try {
            transaction.executeWithoutResult(status -> {
                if (records.lambdaQuery().eq(ProjectSqlExecution::getConfigId, configId)
                        .eq(ProjectSqlExecution::getScriptId, scriptId).count() > 0) {
                    throw new IllegalArgumentException("此脚本已有执行记录，无法删除");
                }
                if (!scripts.removeById(scriptId)) {
                    throw new IllegalStateException("脚本登记信息删除失败，请刷新后重试");
                }
                if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                    return;
                }
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("脚本路径不是普通文件，请核查服务器资源");
                }
                try {
                    Files.move(file, backup);
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
        } catch (RuntimeException failure) {
            if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.move(backup, file);
                } catch (IOException restoreFailure) {
                    failure.addSuppressed(restoreFailure);
                }
            }
            if (failure instanceof UncheckedIOException) {
                throw ((UncheckedIOException) failure).getCause();
            }
            throw failure;
        }
        try {
            Files.deleteIfExists(backup);
        } catch (IOException cleanupFailure) {
            log.warn("脚本登记信息已删除，暂存文件清理失败：{}", backup, cleanupFailure);
        }
    }

    /**
     * 导入包内 SQL 并更新同名文件元数据，保留主键以便按摘要关联历史记录。
     * 调用方必须在项目导入事务内备份原文件，并在事务失败时恢复。
     * @param configId 所属项目
     * @param file 包内 SQL 文件
     * @return 导入后的脚本元数据
     * @throws IOException 文件读取或替换失败
     */
    ProjectSqlScript importScript(Long configId, MultipartFile file) throws IOException {
        return store(configId,file,true);
    }

    private ProjectSqlScript store(Long configId, MultipartFile file, boolean replace) throws IOException {
        DeployConfig config=configs.requireConfig(configId);
        String name=file.getOriginalFilename(); ProjectResourceStorage.validateName(name);
        if (!name.toLowerCase(Locale.ROOT).endsWith(".sql") || file.isEmpty() || file.getSize()>2*1024*1024)
            throw new IllegalArgumentException("请选择不超过 2 MiB 的 UTF-8 .sql 文件");
        byte[] data=file.getBytes();
        if (data.length>2*1024*1024) throw new IllegalArgumentException("脚本超过 2 MiB");
        String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
        if (text.indexOf(0)>=0 || text.trim().isEmpty()) throw new IllegalArgumentException("脚本必须是非空 UTF-8 文本");
        Path target=storage.file("db/lib",config.getCode(),name);
        for (ProjectSqlScript existing:all(configId)) {
            if (name.equalsIgnoreCase(existing.getFileName()) && !name.equals(existing.getFileName()))
                throw new IllegalArgumentException("脚本名大小写冲突，请使用跨平台唯一的文件名："+name);
        }
        ProjectSqlScript previous=scripts.lambdaQuery().eq(ProjectSqlScript::getConfigId,configId)
                .eq(ProjectSqlScript::getFileName,name).one();
        Path staging=Files.createTempFile(target.getParent(),".sql-upload-",".tmp");
        try {
            Files.write(staging,data); String hash=ProjectResourceStorage.hash(staging);
            if (previous!=null && !replace) {
                if (!previous.getSha256().equals(hash)) throw new IllegalArgumentException("同名脚本内容不同，请使用新的脚本文件名，不能覆盖历史执行依据："+name);
                if (!Files.isRegularFile(target) || !hash.equals(ProjectResourceStorage.hash(target)))
                    throw new IllegalArgumentException("服务器脚本已丢失或被外部修改，请先恢复："+name);
                return previous;
            }
            if (Files.exists(target,LinkOption.NOFOLLOW_LINKS)) {
                if (!replace) throw new IllegalArgumentException("服务器存在未登记的同名脚本，请先核查："+name);
                if (!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("脚本路径不是普通文件："+name);
            }
            ProjectSqlScript record=previous==null?new ProjectSqlScript():previous;
            record.setConfigId(configId); record.setFileName(name);
            record.setSha256(hash); record.setSize((long)data.length);
            if (previous==null) record.setCreateTime(LocalDateTime.now());
            record.setUpdateTime(LocalDateTime.now());
            if (replace) Files.move(staging,target,StandardCopyOption.REPLACE_EXISTING);
            else Files.move(staging,target);
            try {
                boolean saved=previous==null?scripts.save(record):scripts.updateById(record);
                if (!saved) throw new IllegalStateException("脚本元数据保存失败");
            } catch (RuntimeException e) {
                if (!replace) Files.deleteIfExists(target);
                throw e;
            }
            return record;
        } finally { Files.deleteIfExists(staging); }
    }

    /**
     * 按上传时间倒序读取文件元数据及选定数据库目标的执行状态，同一时间按主键倒序；无目标时汇总该项目历史。
     * @param configId 所属项目
     * @param connectionId 可选已保存数据库
     * @param database 可选 PostgreSQL 数据库
     * @param schema 可选 Schema/MySQL 数据库
     * @return 不含 SQL 正文的仓库列表
     */
    public List<ScriptView> list(Long configId,String connectionId,String database,String schema) {
        configs.requireConfig(configId);
        String key=connectionId==null || connectionId.isEmpty()?null:target(connectionId,database,schema);
        List<ProjectSqlExecution> history=records.lambdaQuery().eq(ProjectSqlExecution::getConfigId,configId)
                .eq(key!=null,ProjectSqlExecution::getTargetKey,key).orderByDesc(ProjectSqlExecution::getId).list();
        List<ScriptView> result=new ArrayList<>();
        for (ProjectSqlScript script:scripts.lambdaQuery().eq(ProjectSqlScript::getConfigId,configId)
                .orderByDesc(ProjectSqlScript::getCreateTime).orderByDesc(ProjectSqlScript::getId).list()) {
            ScriptView view=new ScriptView(); view.setScript(script);
            for (ProjectSqlExecution row:history) {
                if (!script.getId().equals(row.getScriptId()) || !script.getSha256().equals(row.getScriptHash())) continue;
                if (view.getLastExecution()==null && !"SKIPPED".equals(row.getState())) { view.setLastExecution(row); view.setState(row.getState()); }
                if ("SUCCESS".equals(row.getState())) view.setExecuted(true);
            }
            result.add(view);
        }
        return result;
    }

    /**
     * 按文件名稳定排序返回项目全部脚本。
     * @param configId 所属项目
     * @return 全部元数据
     */
    public List<ProjectSqlScript> all(Long configId) {
        configs.requireConfig(configId);
        return scripts.lambdaQuery().eq(ProjectSqlScript::getConfigId,configId).orderByAsc(ProjectSqlScript::getFileName).orderByAsc(ProjectSqlScript::getId).list();
    }

    /**
     * 解析项目内已登记的不可变 SQL 文件并核对正文摘要。
     * @param configId 所属项目
     * @param scriptId 脚本主键
     * @return 可读的普通文件
     * @throws IOException 文件不可读或摘要异常
     */
    public Path path(Long configId,Long scriptId) throws IOException {
        DeployConfig config=configs.requireConfig(configId); ProjectSqlScript script=require(configId,scriptId);
        Path file=storage.file("db/lib",config.getCode(),script.getFileName());
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || !script.getSha256().equals(ProjectResourceStorage.hash(file)))
            throw new IllegalArgumentException("脚本文件缺失或内容变化："+script.getFileName());
        return file;
    }

    /**
     * 提交持久批次；按选择顺序执行，失败后停止，已成功目标默认跳过。
     * @param configId 所属项目
     * @param input 已确认的脚本列表与数据库目标
     * @return 批次初始快照
     * @throws IOException 脚本无法预览
     * @throws IllegalArgumentException 批次参数无效或脚本摘要已变
     */
    public BatchView submit(Long configId,BatchInput input) throws IOException {
        return submit(configId, input, null);
    }

    synchronized BatchView submit(Long configId, BatchInput input, String expectedTargetKey) throws IOException {
        configs.requireConfig(configId);
        if (input==null || !input.isConfirmed()) throw new IllegalArgumentException("执行前必须确认数据库目标及不可回滚风险");
        if (input.getScriptIds()==null || input.getScriptIds().isEmpty() || input.getScriptIds().size()>100
                || new HashSet<>(input.getScriptIds()).size()!=input.getScriptIds().size()) throw new IllegalArgumentException("请选择 1 至 100 个不重复脚本");
        if (active.size()>=20) throw new IllegalArgumentException("等待执行批次的服务过多，请稍后重试");
        String key=target(input.getConnectionId(),input.getDatabase(),input.getSchema());
        if (expectedTargetKey != null && !expectedTargetKey.equals(key)) {
            throw new IllegalArgumentException("数据库连接已变化，请刷新 Schema 后重新确认");
        }
        String type=connections.definition(input.getConnectionId()).getType();
        List<ProjectSqlScript> selected=new ArrayList<>(); Map<Long,ScriptPreview> previews=new HashMap<>();
        for (Long id:input.getScriptIds()) {
            ProjectSqlScript script=require(configId,id); ScriptPreview preview=executor.preview(path(configId,id).toString());
            if (input.getExpectedHashes()!=null && !Objects.equals(input.getExpectedHashes().get(id),
                    String.format("%064x", new java.math.BigInteger(1, Base64.getDecoder().decode(preview.getHash())))))
                throw new IllegalArgumentException("脚本已变更，请重新确认："+script.getFileName());
            SqlScriptSplitter.split(preview.getContent(),type); selected.add(script); previews.put(id,preview);
        }
        selected.sort(Comparator.comparing(ProjectSqlScript::getFileName));
        if (!active.add(configId)) throw new IllegalArgumentException("此服务已有待执行批次");
        String batchId=UUID.randomUUID().toString(); List<ProjectSqlExecution> rows=new ArrayList<>();
        try {
            transaction.execute(status -> {
                for (ProjectSqlScript script:selected) {
                    boolean done=records.lambdaQuery().eq(ProjectSqlExecution::getConfigId,configId)
                            .eq(ProjectSqlExecution::getScriptId,script.getId()).eq(ProjectSqlExecution::getTargetKey,key)
                            .eq(ProjectSqlExecution::getScriptHash,script.getSha256()).eq(ProjectSqlExecution::getState,"SUCCESS").count()>0;
                    ProjectSqlExecution row=new ProjectSqlExecution(); row.setConfigId(configId); row.setScriptId(script.getId());
                    row.setScriptHash(script.getSha256()); row.setBatchId(batchId); row.setConnectionId(input.getConnectionId());
                    row.setDatabaseName(input.getDatabase()); row.setSchemaName(input.getSchema()); row.setTargetKey(key);
                    row.setState(done&&!input.isAllowRepeat()?"SKIPPED":"PENDING");
                    row.setCreateTime(LocalDateTime.now()); row.setUpdateTime(LocalDateTime.now());
                    if ("SKIPPED".equals(row.getState())) row.setFinishedAt(System.currentTimeMillis());
                    if (!records.save(row)) throw new IllegalStateException("执行台账写入失败"); rows.add(row);
                }
                return null;
            });
            try { worker.submit(() -> run(configId,input,key,rows,previews)); }
            catch (RejectedExecutionException e) {
                for (ProjectSqlExecution row:rows) if ("PENDING".equals(row.getState())) {
                    row.setState("NOT_RUN"); row.setError("执行器已停止，SQL未提交"); finish(row);
                }
                throw e;
            }
        } catch (RuntimeException e) { active.remove(configId); throw e; }
        return batch(configId,batchId);
    }

    /**
     * 查询数据库中完整保存的批次状态，刷新页面不丢失结果。
     * @param configId 所属项目
     * @param batchId 批次 UUID
     * @return 逐脚本状态及汇总
     */
    public BatchView batch(Long configId,String batchId) {
        configs.requireConfig(configId); BatchView view=new BatchView(); view.setId(batchId);
        List<ProjectSqlExecution> rows=records.lambdaQuery().eq(ProjectSqlExecution::getConfigId,configId)
                .eq(ProjectSqlExecution::getBatchId,batchId).orderByAsc(ProjectSqlExecution::getId).list();
        if (rows.isEmpty()) throw new IllegalArgumentException("批次不存在");
        view.setExecutions(rows); view.setState("SUCCESS");
        if (rows.stream().anyMatch(r -> Arrays.asList("FAILED","INTERRUPTED","NOT_RUN").contains(r.getState()))) view.setState("FAILED");
        if (rows.stream().anyMatch(r -> "PENDING".equals(r.getState())||"RUNNING".equals(r.getState()))) view.setState("RUNNING");
        return view;
    }

    /**
     * 读取项目执行历史，可在浏览器关闭后重新查询。
     * @param configId 所属项目
     * @return 最近 500 条执行记录
     */
    public List<ProjectSqlExecution> history(Long configId) {
        configs.requireConfig(configId);
        return records.lambdaQuery().eq(ProjectSqlExecution::getConfigId,configId).orderByDesc(ProjectSqlExecution::getId).last("LIMIT 500").list();
    }

    /** 停止接收任务；中断状态由下次启动收口，不将未知执行标成成功。 */
    @PreDestroy
    public void close() { worker.shutdownNow(); }

    private void run(Long configId,BatchInput input,String key,List<ProjectSqlExecution> rows,Map<Long,ScriptPreview> previews) {
        boolean failed=false;
        try {
            for (ProjectSqlExecution row:rows) {
                if ("SKIPPED".equals(row.getState())) continue;
                if (failed) { row.setState("NOT_RUN"); row.setError("前序脚本失败，未执行"); finish(row); continue; }
                try {
                    if (!key.equals(target(input.getConnectionId(),input.getDatabase(),input.getSchema()))) throw new IllegalArgumentException("数据库连接配置已变化，请重新确认目标");
                    path(configId,row.getScriptId()); ScriptPreview preview=previews.get(row.getScriptId());
                    row.setState("RUNNING"); row.setStartedAt(System.currentTimeMillis()); records.updateById(row);
                    ExecuteInput command=new ExecuteInput(); command.setConnectionId(input.getConnectionId()); command.setDatabase(input.getDatabase());
                    command.setSchema(input.getSchema()); command.setConfirmed(true); command.setScriptPath(preview.getPath()); command.setScriptHash(preview.getHash());
                    ExecutionView task=executor.submit(command); row.setExecutionId(task.getId()); records.updateById(row);
                    while (task.getFinishedAt()==0) { Thread.sleep(150); task=executor.get(task.getId()); }
                    row.setState(task.getState()); row.setError(task.getError());
                    failed=!"SUCCESS".equals(task.getState()); finish(row);
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); row.setState("INTERRUPTED"); row.setError("任务中断，数据库结果需人工核查"); finish(row); failed=true; }
                catch (Exception e) { row.setState("FAILED"); row.setError(e.getMessage()==null?"执行失败，请检查目标数据库":e.getMessage().substring(0,Math.min(e.getMessage().length(),2000))); finish(row); failed=true; }
            }
        } catch (RuntimeException fatal) {
            for (ProjectSqlExecution row:rows) if ("PENDING".equals(row.getState()) || "RUNNING".equals(row.getState())) {
                row.setState("INTERRUPTED"); row.setError("批次状态持久化异常，结果未知，请核查目标数据库");
                try { finish(row); } catch (RuntimeException ignored) { /* Startup recovery reconciles remaining running rows. */ }
            }
        } finally { active.remove(configId); }
    }
    private void finish(ProjectSqlExecution row) { row.setFinishedAt(System.currentTimeMillis()); row.setUpdateTime(LocalDateTime.now()); records.updateById(row); }
    private ProjectSqlScript require(Long configId,Long id) {
        ProjectSqlScript script=scripts.getById(id);
        if (script==null || !configId.equals(script.getConfigId())) throw new IllegalArgumentException("脚本不属于当前服务"); return script;
    }
    String target(String connectionId,String database,String schema) {
        DatabaseConnectionService.Definition d=connections.targetDatabase(connections.definition(connectionId),database);
        try {
            String targetDatabase=Objects.toString(d.getDatabase(),"");
            String targetSchema=Objects.toString(schema,"");
            if ("MYSQL".equals(d.getType())) {
                if (!targetSchema.isEmpty()) targetDatabase=targetSchema;
                targetSchema="";
            }
            String plain=String.join("\u0000",d.getId(),d.getType(),d.getHost(),String.valueOf(d.getPort()),
                    targetDatabase,Objects.toString(d.getUsername(),""),Objects.toString(d.getOracleMode(),""),targetSchema);
            byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(plain.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
