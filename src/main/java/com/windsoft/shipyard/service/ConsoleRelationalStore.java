package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import com.windsoft.shipyard.dto.ConsoleAccount;
import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.Parameter;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.ProjectProfile;
import com.windsoft.shipyard.entity.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import javax.annotation.PostConstruct;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 控制台类型化关系存储及旧 JSON 的单次事务迁移，不存储整份 JSON
 */
@Service
@DependsOnDatabaseInitialization
@RequiredArgsConstructor
public class ConsoleRelationalStore {
    private static final String MIGRATION = "legacy-json-v1";
    private static final String SINGLETON = "default";
    private final ConsoleAccountRecordService accounts;
    private final ConsoleLoginTokenService tokens;
    private final ConsoleWorkDirectoryService directories;
    private final ConsoleProjectProfileService profiles;
    private final ConsoleProjectParameterService parameters;
    private final ConsoleDatabaseConnectionService connections;
    private final ConsoleCredentialKeyService keys;
    private final ConsoleRuntimeBindingService bindings;
    private final ConsolePlatformDefaultService defaults;
    private final ConsoleStorageMigrationRecordService migrations;
    private final ObjectMapper mapper;
    private final Environment environment;
    private final TransactionTemplate transaction;

    /**
     * 在所有业务服务读取前，以一个事务完成旧文件校验、导入及完成标记；失败不留半成品。
     * @throws IllegalStateException 旧文件损坏、已有不明数据或密钥缺失时拒绝启动
     */
    @PostConstruct
    public void initialize() {
        transaction.execute(status -> {
            if (migrations.lambdaQuery().eq(ConsoleStorageMigrationRecord::getMigrationCode, MIGRATION).one() != null) return null;
            long existing = accounts.count()+tokens.count()+directories.count()+profiles.count()+parameters.count()
                    +connections.count()+keys.count()+bindings.count()+defaults.count();
            if (existing != 0) throw new IllegalStateException("控制台存在未标记迁移的关系数据，拒绝覆盖；请核对迁移状态");
            migrateLegacy();
            return null;
        });
    }

    private void migrateLegacy() {
        String root = environment.getProperty("user.dir", System.getProperty("user.dir"));
        String auth = environment.getProperty("app.auth.store", root+"/db/console-users.json");
        String project = environment.getProperty("app.project-console.store", root+"/db/project-console.json");
        String db = environment.getProperty("app.database-console.store", auth+".databases.json");
        Map<Path,byte[]> sources = new LinkedHashMap<>();
        ConsoleAuthService.AccountStore a = legacy(auth, ConsoleAuthService.AccountStore.class, sources);
        if (a != null) {
            if(a.getVersion()!=1 || a.getAccounts()==null || a.getAccounts().isEmpty()
                    || a.getAccounts().values().stream().filter(Objects::nonNull).noneMatch(ConsoleAccount::isEnabled)) throw invalid("账号");
            a.getAccounts().forEach((name,v)-> {
                if(v==null || !name.equals(v.getUsername()) || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{2,63}")
                        || v.getRevision()<0 || !digest32(v.getSalt()) || !digest32(v.getPasswordHash())) throw invalid("账号摘要");
            });
            saveAccounts(a.getAccounts());
        }
        ConsoleLoginPersistenceService.TokenStore t = legacy(environment.getProperty("app.auth.login-store",auth+".logins.json"), ConsoleLoginPersistenceService.TokenStore.class,sources);
        if(t!=null) {
            if(t.getVersion()!=1 || t.getEntries()==null || t.getEntries().values().contains(null)) throw invalid("登录凭证");
            t.getEntries().forEach((digest,v)-> {
                if(!digest32(digest) || v.getUsername()==null || !v.getUsername().matches("[A-Za-z0-9][A-Za-z0-9._-]{2,63}")
                        || v.getRevision()<0 || v.getExpiresAt()<=0) throw invalid("登录凭证内容");
            });
            saveTokens(t);
        }
        ProjectConsoleSettings p = legacy(project, ProjectConsoleSettings.class,sources);
        if(p!=null) {
            if(p.getVersion()!=1 || p.getProjects()==null || p.getJavaRoot()==null || p.getPythonRoot()==null) throw invalid("项目配置");
            saveProjectSettings(p);
        }
        DatabaseConnectionService.Settings d = legacy(db,DatabaseConnectionService.Settings.class,sources);
        DatabaseConnectionService.KeyMaterial k = legacy(db+".key.json",DatabaseConnectionService.KeyMaterial.class,sources);
        if(k!=null && !digest32(k.getKey())) throw invalid("连接密钥格式");
        if(d!=null) {
            if(d.getVersion()!=1 || d.getConnections()==null || d.getConnections().values().contains(null)) throw invalid("数据库连接");
            validateLegacyCredentials(d,k);
            saveConnections(d);
        }
        if(k!=null) saveKey(k);
        ProjectRuntimeService.Store b = legacy(environment.getProperty("app.runtime-management.store",root+"/db/project-runtime.json"),ProjectRuntimeService.Store.class,sources);
        if(b!=null) {
            if(b.getVersion()!=1 || b.getBindings()==null || b.getBindings().values().contains(null))throw invalid("运行绑定");
            saveBindings(b.getBindings());
        }
        PlatformUpdateSettings f = legacy(environment.getProperty("app.platform-update.store",project+".platform-update.json"),PlatformUpdateSettings.class,sources);
        if(f!=null) savePlatformDefaults(f);
        try {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            for(Map.Entry<Path,byte[]> source:sources.entrySet()) {
                if(!Arrays.equals(source.getValue(),Files.readAllBytes(source.getKey())))throw invalid("迁移时源文件发生变化");
                digest.update(source.getKey().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update(source.getValue());
            }
            ConsoleStorageMigrationRecord marker=new ConsoleStorageMigrationRecord();marker.setMigrationCode(MIGRATION);
            marker.setSourceFingerprint(Base64.getEncoder().encodeToString(digest.digest()));marker.setSourceFileCount(sources.size());
            marker.setImportedRowCount((int)(accounts.count()+tokens.count()+directories.count()+profiles.count()+parameters.count()+connections.count()+keys.count()+bindings.count()+defaults.count()));
            stamp(marker,null);if(!migrations.save(marker))throw invalid("迁移标记保存失败");
        }catch(java.io.IOException | java.security.NoSuchAlgorithmException ex){throw new IllegalStateException("旧配置迁移校验失败",ex);}
    }

    private <T>T legacy(String name,Class<T> type,Map<Path,byte[]> sources) {
        Path p=Paths.get(name).toAbsolutePath().normalize();
        if(!Files.exists(p))return null;
        try {
            byte[] bytes=Files.readAllBytes(p);
            JsonNode tree=mapper.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            if(tree==null || !tree.isObject()) throw invalid("旧文件必须是非空对象");
            String[] required;
            if(type==ConsoleAuthService.AccountStore.class) required=new String[]{"version","accounts"};
            else if(type==ConsoleLoginPersistenceService.TokenStore.class) required=new String[]{"version","entries"};
            else if(type==ProjectConsoleSettings.class) required=new String[]{"version","javaRoot","pythonRoot","projects"};
            else if(type==DatabaseConnectionService.Settings.class) required=new String[]{"version","connections"};
            else if(type==DatabaseConnectionService.KeyMaterial.class) required=new String[]{"key"};
            else if(type==ProjectRuntimeService.Store.class) required=new String[]{"version","bindings"};
            else required=new String[]{"artifactName","uploadDirectory",tree.has("startupCommand")?"startupCommand":"startupScript"};
            for(String field:required) if(!tree.hasNonNull(field)) throw invalid("旧文件缺少必填字段: "+field);
            T result=mapper.treeToValue(tree,type);
            sources.put(p,bytes);
            return result;
        } catch(java.io.IOException ex){throw new IllegalStateException("旧配置无法迁移，请修复文件后重启: "+p,ex);}
    }

    private boolean digest32(String value) {
        if(value==null || value.length()!=44) return false;
        try {return Base64.getDecoder().decode(value).length==32;}
        catch(IllegalArgumentException ex){return false;}
    }

    private void validateLegacyCredentials(DatabaseConnectionService.Settings value,DatabaseConnectionService.KeyMaterial key) {
        for(DatabaseConnectionService.Definition connection:value.getConnections().values()) {
            if(connection.getEncryptedPassword()==null) continue;
            if(key==null) throw invalid("连接密钥缺失");
            try {
                byte[] bytes=Base64.getDecoder().decode(connection.getEncryptedPassword());
                if(bytes.length<28) throw invalid("连接密文长度");
                Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(Base64.getDecoder().decode(key.getKey()),"AES"),
                        new GCMParameterSpec(128,Arrays.copyOf(bytes,12)));
                byte[] plain=cipher.doFinal(Arrays.copyOfRange(bytes,12,bytes.length));
                Arrays.fill(plain,(byte)0);
            } catch(java.security.GeneralSecurityException | IllegalArgumentException ex) {
                throw new IllegalStateException("旧配置迁移失败: 连接密钥与密文不匹配，请恢复配套文件",ex);
            }
        }
    }
    private IllegalStateException invalid(String domain){return new IllegalStateException("旧配置迁移失败: "+domain);}

    /**
     * 读取账号摘要，不包含明文密码。
     * @return 以账号名称索引的账号
     */
    public Map<String,ConsoleAccount> loadAccounts(){
        Map<String,ConsoleAccount> result=new LinkedHashMap<>();
        for(ConsoleAccountRecord r:accounts.lambdaQuery().orderByAsc(ConsoleAccountRecord::getId).list()){
            ConsoleAccount v=new ConsoleAccount();v.setUsername(r.getUsername());v.setEnabled(r.getIsEnabled()==1);
            v.setMustChangePassword(r.getIsPasswordChangeRequired()==1);v.setRevision(r.getRevision());v.setSalt(r.getPasswordSalt());v.setPasswordHash(r.getPasswordHash());result.put(v.getUsername(),v);
        }return result;
    }
    /**
     * 事务保存账号集合，删除均使用明确主键。
     * @param values 账号状态
     */
    @Transactional(rollbackFor=Exception.class)
    public void saveAccounts(Map<String,ConsoleAccount> values){
        List<ConsoleAccountRecord> rows=new ArrayList<>();values.forEach((name,v)->{ConsoleAccountRecord r=new ConsoleAccountRecord();r.setUsername(name);r.setIsEnabled(v.isEnabled()?1:0);r.setIsPasswordChangeRequired(v.isMustChangePassword()?1:0);r.setRevision(v.getRevision());r.setPasswordSalt(v.getSalt());r.setPasswordHash(v.getPasswordHash());rows.add(r);});
        sync(accounts,rows,ConsoleAccountRecord::getUsername);
    }
    /**
     * 读取持久登录摘要。
     * @return 登录摘要集合
     */
    public ConsoleLoginPersistenceService.TokenStore loadTokens(){
        ConsoleLoginPersistenceService.TokenStore out=new ConsoleLoginPersistenceService.TokenStore();
        for(ConsoleLoginToken r:tokens.lambdaQuery().orderByAsc(ConsoleLoginToken::getId).list()){
            ConsoleLoginPersistenceService.Token v=new ConsoleLoginPersistenceService.Token();v.setUsername(r.getUsername());v.setRevision(r.getAccountRevision());v.setExpiresAt(r.getExpiresAt());out.getEntries().put(r.getTokenDigest(),v);
        }return out;
    }
    /**
     * 事务替换登录摘要，保留未撤销令牌的 ID。
     * @param value 令牌集合
     */
    @Transactional(rollbackFor=Exception.class)
    public void saveTokens(ConsoleLoginPersistenceService.TokenStore value){
        List<ConsoleLoginToken> rows=new ArrayList<>();value.getEntries().forEach((key,v)->{ConsoleLoginToken r=new ConsoleLoginToken();r.setTokenDigest(key);r.setUsername(v.getUsername());r.setAccountRevision(v.getRevision());r.setExpiresAt(v.getExpiresAt());rows.add(r);});sync(tokens,rows,ConsoleLoginToken::getTokenDigest);
    }
    /**
     * 读取工作目录、项目运行设置和按序排列的参数。
     * @return 项目设置快照
     */
    public ProjectConsoleSettings loadProjectSettings(){
        ProjectConsoleSettings out=new ProjectConsoleSettings();ConsoleWorkDirectory root=directories.lambdaQuery().eq(ConsoleWorkDirectory::getSettingsCode,SINGLETON).one();
        if(root!=null){out.setJavaRoot(root.getJavaRoot());out.setPythonRoot(root.getPythonRoot());}
        for(ConsoleProjectProfile r:profiles.lambdaQuery().orderByAsc(ConsoleProjectProfile::getId).list()){
            ProjectProfile p=new ProjectProfile();p.setRuntime(r.getRuntimeType());p.setScript(r.getScriptName());p.setHealthUrl(r.getHealthUrl());out.getProjects().put(r.getConfigId().toString(),p);
        }
        for(ConsoleProjectParameter r:parameters.lambdaQuery().orderByAsc(ConsoleProjectParameter::getSortOrder,ConsoleProjectParameter::getId).list()){
            ProjectProfile p=out.getProjects().get(r.getConfigId().toString());if(p==null)throw invalid("参数缺少项目配置");
            Parameter v=new Parameter();v.setName(r.getParameterName());v.setLabel(r.getDisplayLabel());v.setDefaultValue(r.getDefaultValue());v.setValue(r.getProjectValue());v.setSecret(r.getIsSecret()==1);v.setRequired(r.getIsRequired()==1);p.getParameters().add(v);
        }return out;
    }
    /**
     * 目录、项目及参数在同一事务提交。
     * @param value 项目设置
     */
    @Transactional(rollbackFor=Exception.class)
    public void saveProjectSettings(ProjectConsoleSettings value){
        ConsoleWorkDirectory root=new ConsoleWorkDirectory();root.setSettingsCode(SINGLETON);root.setJavaRoot(value.getJavaRoot());root.setPythonRoot(value.getPythonRoot());sync(directories,Collections.singletonList(root),ConsoleWorkDirectory::getSettingsCode);
        List<ConsoleProjectProfile> rs=new ArrayList<>();List<ConsoleProjectParameter> ps=new ArrayList<>();
        value.getProjects().forEach((id,v)->{
            if(v==null || v.getParameters()==null)throw invalid("空项目参数");
            ConsoleProjectProfile r=new ConsoleProjectProfile();r.setConfigId(Long.valueOf(id));r.setRuntimeType(v.getRuntime());r.setScriptName(v.getScript());r.setHealthUrl(v.getHealthUrl());rs.add(r);
            int order=0;for(Parameter p:v.getParameters()) {ConsoleProjectParameter t=new ConsoleProjectParameter();t.setConfigId(r.getConfigId());t.setParameterName(p.getName());t.setDisplayLabel(p.getLabel());t.setDefaultValue(p.getDefaultValue());t.setProjectValue(p.getValue());t.setIsSecret(p.isSecret()?1:0);t.setIsRequired(p.isRequired()?1:0);t.setSortOrder(order++);ps.add(t);}
        });sync(profiles,rs,ConsoleProjectProfile::getConfigId);sync(parameters,ps,r->r.getConfigId()+":"+r.getParameterName());
    }
    /**
     * 读取数据库连接，返回内部密文模型。
     * @return 连接集合
     */
    public DatabaseConnectionService.Settings loadConnections(){
        DatabaseConnectionService.Settings out=new DatabaseConnectionService.Settings();
        for(ConsoleDatabaseConnection r:connections.lambdaQuery().orderByAsc(ConsoleDatabaseConnection::getId).list()){
            DatabaseConnectionService.Definition v=new DatabaseConnectionService.Definition();v.setId(r.getConnectionCode());v.setName(r.getConnectionName());v.setType(r.getDatabaseType());v.setHost(r.getHost());v.setPort(r.getPort());v.setDatabase(r.getDatabaseName());v.setUsername(r.getUsername());v.setEncryptedPassword(r.getEncryptedPassword());v.setSslMode(r.getSslMode());v.setOracleMode(r.getOracleMode());out.getConnections().put(v.getId(),v);
        }return out;
    }
    /**
     * 事务保存连接，不解密数据库密码。
     * @param value 内部连接定义
     */
    @Transactional(rollbackFor=Exception.class)
    public void saveConnections(DatabaseConnectionService.Settings value){
        List<ConsoleDatabaseConnection> rows=new ArrayList<>();value.getConnections().forEach((id,v)->{
            if(!id.equals(v.getId()))throw invalid("连接标识不一致");ConsoleDatabaseConnection r=new ConsoleDatabaseConnection();r.setConnectionCode(id);r.setConnectionName(v.getName());r.setDatabaseType(v.getType());r.setHost(v.getHost());r.setPort(v.getPort());r.setDatabaseName(v.getDatabase());r.setUsername(v.getUsername());r.setEncryptedPassword(v.getEncryptedPassword());r.setSslMode(v.getSslMode());r.setOracleMode(v.getOracleMode());rows.add(r);
        });sync(connections,rows,ConsoleDatabaseConnection::getConnectionCode);
    }
    /**
     * 读取服务端凭据密钥，不通过 HTTP 返回。
     * @return 密钥；未初始化为 null
     */
    public DatabaseConnectionService.KeyMaterial loadKey(){ConsoleCredentialKey r=keys.lambdaQuery().eq(ConsoleCredentialKey::getKeyCode,SINGLETON).one();if(r==null)return null;DatabaseConnectionService.KeyMaterial v=new DatabaseConnectionService.KeyMaterial();v.setKey(r.getKeyMaterial());return v;}
    /**
     * 保存 AES 密钥，备份数据库应按敏感文件保护。
     * @param value 密钥材料
     */
    @Transactional(rollbackFor=Exception.class)
    public void saveKey(DatabaseConnectionService.KeyMaterial value){ConsoleCredentialKey r=new ConsoleCredentialKey();r.setKeyCode(SINGLETON);r.setKeyMaterial(value.getKey());r.setAlgorithm("AES-256-GCM");sync(keys,Collections.singletonList(r),ConsoleCredentialKey::getKeyCode);}
    /**
     * 读取进程/容器身份绑定。
     * @return 项目索引的绑定
     */
    public Map<String,ProjectRuntimeService.Binding> loadBindings(){
        Map<String,ProjectRuntimeService.Binding> out=new LinkedHashMap<>();for(ConsoleRuntimeBinding r:bindings.list()){
            ProjectRuntimeService.Binding v=new ProjectRuntimeService.Binding();v.setType(r.getRuntimeType());v.setRuntimeId(r.getRuntimeId());v.setFingerprint(r.getFingerprint());v.setStartCommand(r.getStartCommand());v.setHealthUrl(r.getHealthUrl());v.setStartUncertain(r.getIsStartUncertain()==1);v.setControlDisabledReason(r.getControlDisabledReason());out.put(r.getConfigId().toString(),v);
        }return out;
    }
    /**
     * 在事务中保存运行安全状态。
     * @param value 项目绑定
     */
    @Transactional(rollbackFor=Exception.class)
    public void saveBindings(Map<String,ProjectRuntimeService.Binding> value){
        List<ConsoleRuntimeBinding> rows=new ArrayList<>();value.forEach((id,v)->{ConsoleRuntimeBinding r=new ConsoleRuntimeBinding();r.setConfigId(Long.valueOf(id));r.setRuntimeType(v.getType());r.setRuntimeId(v.getRuntimeId());r.setFingerprint(v.getFingerprint());r.setStartCommand(v.getStartCommand());r.setHealthUrl(v.getHealthUrl());r.setIsStartUncertain(v.isStartUncertain()?1:0);r.setControlDisabledReason(v.getControlDisabledReason());rows.add(r);});sync(bindings,rows,ConsoleRuntimeBinding::getConfigId);
    }
    /**
     * 读取初次启动平台信息。
     * @return 首次启动快照；未保存为 null
     */
    public PlatformUpdateSettings loadPlatformDefaults(){ConsolePlatformDefault r=defaults.lambdaQuery().eq(ConsolePlatformDefault::getSettingsCode,SINGLETON).one();return r==null?null:new PlatformUpdateSettings(r.getArtifactName(),r.getUploadDirectory(),r.getStartupScript());}
    /**
     * 保存初次启动平台信息。
     * @param value 首次启动快照
     */
    @Transactional(rollbackFor=Exception.class)
    public void savePlatformDefaults(PlatformUpdateSettings value){ConsolePlatformDefault r=new ConsolePlatformDefault();r.setSettingsCode(SINGLETON);r.setArtifactName(value.getArtifactName());r.setUploadDirectory(value.getUploadDirectory());r.setStartupScript(value.getStartupCommand());sync(defaults,Collections.singletonList(r),ConsolePlatformDefault::getSettingsCode);}

    private <T extends ConsolePersistentRecord,K>void sync(IService<T> service,List<T> values,Function<T,K> key){
        Map<K,T> old=service.list().stream().collect(Collectors.toMap(key,Function.identity(),(a,b)->{throw invalid("重复关系键");},LinkedHashMap::new));
        Set<K> seen=new HashSet<>();for(T v:values){K k=key.apply(v);if(k==null || !seen.add(k))throw invalid("重复或空业务键");T existing=old.remove(k);stamp(v,existing);if(!service.saveOrUpdate(v))throw invalid("关系数据保存失败");}
        List<Long> stale=old.values().stream().map(ConsolePersistentRecord::getId).collect(Collectors.toList());
        if(!stale.isEmpty()&&!service.removeByIds(stale))throw invalid("旧关系数据删除失败");
    }
    private void stamp(ConsolePersistentRecord value,ConsolePersistentRecord existing){LocalDateTime now=LocalDateTime.now();if(existing!=null){value.setId(existing.getId());value.setCreateTime(existing.getCreateTime());}else value.setCreateTime(now);value.setUpdateTime(now);}
}
