package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectRuntimeBindingRequest;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.entity.DeployConfig;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import javax.annotation.PostConstruct;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 项目运行实例绑定、身份校验、启停与健康读取，独立持久化而不改动现有 SQLite
 */
@Slf4j
@Service
public class ProjectRuntimeService {
    private static final String RUNTIME_VALUE_343_97 = "UNHEALTHY";
    private static final String RUNTIME_VALUE_343_85 = "HEALTHY";
    private static final String RUNTIME_VALUE_343_53 = "UP";
    private static final String RUNTIME_VALUE_341_37 = "{";
    private static final int RUNTIME_VALUE_339_27 = 8192;
    private static final int RUNTIME_VALUE_326_35 = 300;
    private static final int RUNTIME_VALUE_326_22 = 200;
    private static final String RUNTIME_VALUE_315_134 = "::1";
    private static final String RUNTIME_VALUE_315_126 = "[::1]";
    private static final String RUNTIME_VALUE_315_114 = "localhost";
    private static final String RUNTIME_VALUE_315_102 = "127.0.0.1";
    private static final String RUNTIME_VALUE_315_35 = "https";
    private static final String RUNTIME_VALUE_315_28 = "http";
    private static final String RUNTIME_VALUE_307_81 = "/c";
    private static final String RUNTIME_VALUE_307_71 = "cmd.exe";
    private static final String RUNTIME_VALUE_307_24 = "CMD";
    private static final String RUNTIME_VALUE_306_130 = "-Command";
    private static final String RUNTIME_VALUE_306_112 = "-NonInteractive";
    private static final String RUNTIME_VALUE_306_99 = "-NoProfile";
    private static final String RUNTIME_VALUE_306_92 = "pwsh";
    private static final String RUNTIME_VALUE_306_75 = "powershell.exe";
    private static final String RUNTIME_VALUE_306_13 = "POWERSHELL";
    private static final String RUNTIME_VALUE_305_88 = "-lc";
    private static final String RUNTIME_VALUE_305_76 = "/bin/bash";
    private static final String RUNTIME_VALUE_305_69 = "bash";
    private static final String RUNTIME_VALUE_305_13 = "BASH";
    private static final String RUNTIME_VALUE_304_77 = "DIRECT 执行器不接受运行启动命令，请将项目执行器设为 BASH/CMD/POWERSHELL/AUTO";
    private static final String RUNTIME_VALUE_304_13 = "DIRECT";
    private static final String RUNTIME_VALUE_286_107 = "Could not remove runtime temp file {}";
    private static final String RUNTIME_VALUE_257_132 = "未识别到有效运行实例，启停已禁用；请先完成带 PID/容器标识的部署或验证绑定";
    private static final String RUNTIME_VALUE_251_118 = "平台自身请使用平台更新流程，禁止通过运行管理停止";
    private static final String RUNTIME_VALUE_250_93 = "前端静态文件配置不支持进程启停";
    private static final String RUNTIME_VALUE_250_14 = "BACKEND";
    private static final String RUNTIME_VALUE_244_13 = "CONTAINER";
    private static final String RUNTIME_VALUE_243_13 = "PROCESS";
    private static final String RUNTIME_VALUE_227_90 = "不能验证实例身份，已禁止停止";
    private static final String RUNTIME_VALUE_226_13 = "STOPPED";
    private static final String RUNTIME_VALUE_207_105 = "命令已执行但未返回唯一 PID，结果未知；请检查后手动绑定，勿重复点击启动";
    private static final String RUNTIME_VALUE_207_58 = "PROCESS:";
    private static final String RUNTIME_VALUE_205_82 = "启动命令失败，请检查脚本日志";
    private static final String RUNTIME_VALUE_196_91 = "当前实例不能安全启动；请检查绑定身份或补充独立启动命令";
    private static final String RUNTIME_VALUE_195_13 = "RUNNING";
    private static final String RUNTIME_VALUE_136_72 = "进程不存在，不能建立可验证绑定";
    private static final String RUNTIME_VALUE_133_152 = "运行启动命令必须填写具体参数，不支持部署参数占位符";
    private static final String RUNTIME_MESSAGE_1 = "禁止绑定 Shipyard 自身进程";
    private static final String PROCESS_NAME_SEPARATOR = "@";
    private static final String TYPE_PROCESS = "PROCESS";
    private static final String STATE_RUNNING = "RUNNING";
    private static final String RUNTIME_MESSAGE_5 = "上次启动结果不明确，已禁用重复启动；请检查目标后重新绑定";
    private static final String UNSUPPORTED_STORE_VERSION = "Unsupported store version";
    private static final String DEPLOY_ARGUMENT_PLACEHOLDER = "{{DEPLOY_ARGS}}";
    private final DeployConfigService configService;
    private final RuntimeNativeAdapter nativeAdapter;
    private final RuntimeCommandRunner runner;
    private final RuntimeOutputParser parser;
    private final ObjectMapper objectMapper;
    private final Path store;
    private final Map<String, Binding> bindings = new LinkedHashMap<>();
    private String storeError;

    /**
     * 创建运行管理服务。
     * @param configService 现有项目配置服务
     * @param nativeAdapter 操作系统进程与容器适配器
     * @param runner 有界运行命令执行器
     * @param parser 启动脚本输出解析器
     * @param objectMapper JSON 序列化组件
     * @param storePath 独立持久化文件路径
     */
    public ProjectRuntimeService(DeployConfigService configService, RuntimeNativeAdapter nativeAdapter,
            RuntimeCommandRunner runner, RuntimeOutputParser parser, ObjectMapper objectMapper,
            @Value("${app.runtime-management.store:${user.dir}/db/project-runtime.json}") String storePath) {
        this.configService = configService; this.nativeAdapter = nativeAdapter; this.runner = runner;
        this.parser = parser; this.objectMapper = objectMapper; this.store = Paths.get(storePath).toAbsolutePath().normalize();
    }

    /** 读取持久化绑定；文件损坏时禁用操作，不静默丢弃绑定。 */
    @PostConstruct
    public synchronized void load() {
        if (!Files.exists(store)) { return; }
        try {
            Store saved = objectMapper.readValue(store.toFile(), Store.class);
            if (saved.getVersion() != 1 || saved.getBindings() == null) { throw new IllegalStateException(UNSUPPORTED_STORE_VERSION); }
            bindings.putAll(saved.getBindings());
        } catch (Exception ex) { storeError = "运行绑定文件无法读取，请管理员恢复备份后重启"; log.error("Cannot read runtime binding store {}", store, ex); }
    }

    /**
     * 查询运行状态；存在不等于应用健康。
     * @param configId 项目配置 ID
     * @return 运行状态与已配置的健康检查结果
     */
    public synchronized ProjectRuntimeStatus status(Long configId) {
        requireConfig(configId); requireStore();
        Binding binding = bindings.get(configId.toString());
        if (binding == null) { return unbound(); }
        ProjectRuntimeStatus status = base(binding);
        if (binding.getControlDisabledReason() != null) {
            status.setBound(false); status.setRuntimeId(null); status.setState("DISABLED");
            status.setHealth("UNKNOWN"); status.setMessage(binding.getControlDisabledReason());
            return status;
        }
        try {
            RuntimeNativeAdapter.Identity current = identity(binding.getType(), binding.getRuntimeId());
            if (current == null) {
                status.setState("STOPPED"); status.setHealth("UNKNOWN"); status.setMessage("进程已退出");
                status.setCanStart(hasStartCommand(binding) && !binding.isStartUncertain());
                if (binding.isStartUncertain()) { status.setMessage(RUNTIME_MESSAGE_5); }
                return status;
            }
            if (!binding.getFingerprint().equals(current.getFingerprint())) {
                status.setState("IDENTITY_MISMATCH"); status.setHealth("UNKNOWN");
                status.setMessage("实例身份已变化或 PID 被复用，已禁止启停，请核实后重新绑定"); return status;
            }
            status.setState(current.getState()); status.setHealth("RUNNING".equals(current.getState()) ? current.getHealth() : "UNKNOWN");
            status.setCanStart("STOPPED".equals(current.getState()) && "CONTAINER".equals(binding.getType()));
            status.setCanStop("RUNNING".equals(current.getState()));
            if (STATE_RUNNING.equals(current.getState()) && binding.getHealthUrl() != null && !binding.getHealthUrl().isEmpty()) {
                status.setHealth(httpHealth(binding.getHealthUrl()));
            }
            status.setMessage("UNKNOWN".equals(status.getHealth()) ? "仅确认实例状态；未配置或未提供健康探针" : "健康状态来自配置的 HTTP 探针或 Docker HEALTHCHECK");
        } catch (Exception ex) {
            status.setState("UNKNOWN"); status.setHealth("UNKNOWN"); status.setMessage("读取失败：" + safeMessage(ex));
        }
        return status;
    }

    /**
     * 手动绑定经过实际验证的进程或容器，保存单独的启动命令与可选健康地址。
     * @param configId 项目 ID
     * @param request 绑定信息
     * @return 最新状态
     * @throws IllegalArgumentException 实例不存在、身份不符或参数非法
     */
    public synchronized ProjectRuntimeStatus bind(Long configId, ProjectRuntimeBindingRequest request) {
        requireConfig(configId); requireStore();
        String type = request.getType().trim().toUpperCase(Locale.ROOT);
        String id = request.getRuntimeId().trim();
        if (TYPE_PROCESS.equals(type) && id.equals(java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split(PROCESS_NAME_SEPARATOR)[0])) { throw new IllegalArgumentException(RUNTIME_MESSAGE_1); }
        validateHealth(request.getHealthUrl());
        if (request.getStartCommand() != null && request.getStartCommand().contains(DEPLOY_ARGUMENT_PLACEHOLDER)) { throw new IllegalArgumentException(RUNTIME_VALUE_133_152); }
        try {
            RuntimeNativeAdapter.Identity identity = identity(type,id);
            if (identity == null) { throw new IllegalArgumentException(RUNTIME_VALUE_136_72); }
            assertUnique(configId,type,identity.getId());
            Binding binding = new Binding(); binding.setType(type); binding.setRuntimeId(identity.getId());
            binding.setFingerprint(identity.getFingerprint()); binding.setStartCommand(trim(request.getStartCommand()));
            binding.setHealthUrl(trim(request.getHealthUrl()));
            save(configId,binding);
            log.info("Runtime bound: config={}, type={}, id={}", configId,type,identity.getId());
            return status(configId);
        } catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new ResponseStatusException(HttpStatus.CONFLICT,"无法验证运行实例："+safeMessage(ex),ex); }
    }

    /**
     * 部署成功后从输出自动绑定；识别或校验失败时禁用启停，不影响部署结果。
     * @param configId 项目 ID
     * @param output 已成功退出的脚本输出
     */
    public synchronized void capture(Long configId, String output) {
        try {
            requireConfig(configId); requireStore();
            String parsed = parser.parse(output);
            if (parsed == null) {
                disableControl(configId, "未识别到唯一有效的 PID 或容器标识，启停已禁用；重新部署或验证绑定后恢复");
                return;
            }
            Binding old = bindings.get(configId.toString());
            ProjectRuntimeBindingRequest request = new ProjectRuntimeBindingRequest();
            request.setType(parsed.substring(0,parsed.indexOf(':'))); request.setRuntimeId(parsed.substring(parsed.indexOf(':')+1));
            if (old != null) { request.setStartCommand(old.getStartCommand()); request.setHealthUrl(old.getHealthUrl()); }
            bind(configId,request);
        } catch (Exception ex) {
            disableControl(configId, "无法验证本次部署的运行实例，启停已禁用；请核实 PID 或容器标识后重新绑定");
            log.warn("Runtime auto-bind disabled for config {}: {}",configId,safeMessage(ex));
        }
    }

    private void disableControl(Long configId, String reason) {
        Binding old = bindings.get(configId.toString());
        Binding disabled = old == null ? new Binding() : objectMapper.convertValue(old, Binding.class);
        disabled.setControlDisabledReason(reason);
        disabled.setRuntimeId(null); disabled.setFingerprint(null);
        // Never keep a stale actionable identity, even if persistence fails.
        bindings.put(configId.toString(), disabled);
        try { requireStore(); save(configId, disabled); }
        catch (Exception ex) {
            storeError = "运行管理安全状态无法保存，已禁用所有启停；请管理员修复绑定存储后重启";
            log.error("Could not persist disabled runtime control for config {}", configId, ex);
        }
    }

    /**
     * 启动绑定容器，或执行单独配置的进程启动命令，不自动重放部署命令。
     * @param configId 项目 ID
     * @return 刷新后的状态
     */
    public synchronized ProjectRuntimeStatus start(Long configId) {
        DeployConfig config = requireConfig(configId); requireStore();
        Binding binding = requireBinding(configId);
        ProjectRuntimeStatus before = status(configId);
        if (RUNTIME_VALUE_195_13.equals(before.getState())) { return before; }
        if (!before.isCanStart()) { throw new ResponseStatusException(HttpStatus.CONFLICT,RUNTIME_VALUE_196_91); }
        try {
            if (RUNTIME_VALUE_244_13.equals(binding.getType())) { nativeAdapter.controlContainer(binding.getRuntimeId(),binding.getFingerprint(),true); }
            else {
                Binding pending=objectMapper.convertValue(binding,Binding.class);
                pending.setStartUncertain(true);
                pending.setControlDisabledReason("启动结果尚未取得有效 PID，启停已禁用；核实实例后重新绑定");
                save(configId,pending);
                RuntimeCommandRunner.Result result = runner.run(shell(config.getCommandExecutor(),binding.getStartCommand()), workingDirectory(config),45);
                if (result.getExitCode() != 0) { throw new IllegalStateException(RUNTIME_VALUE_205_82); }
                String parsed = parser.parse(result.getOutput());
                if (parsed == null || !parsed.startsWith(RUNTIME_VALUE_207_58)) { throw new IllegalStateException(RUNTIME_VALUE_207_105); }
                ProjectRuntimeBindingRequest request = new ProjectRuntimeBindingRequest();
                request.setType("PROCESS");request.setRuntimeId(parsed.substring(8));request.setStartCommand(binding.getStartCommand());request.setHealthUrl(binding.getHealthUrl());
                bind(configId,request);
            }
            log.info("Runtime start requested: config={}",configId);
            return status(configId);
        } catch (Exception ex) { throw conflict(ex); }
    }

    /**
     * 停止当前绑定实例，不按名称批量查杀，不强制终止或删除容器。
     * @param configId 项目 ID
     * @return 最新状态，进程退出未完成时如实返回运行中
     */
    public synchronized ProjectRuntimeStatus stop(Long configId) {
        requireConfig(configId);requireStore();
        Binding binding = requireBinding(configId);
        ProjectRuntimeStatus before = status(configId);
        if (RUNTIME_VALUE_226_13.equals(before.getState())) { return before; }
        if (!before.isCanStop()) { throw new ResponseStatusException(HttpStatus.CONFLICT,RUNTIME_VALUE_227_90); }
        try {
            if (RUNTIME_VALUE_244_13.equals(binding.getType())) { nativeAdapter.controlContainer(binding.getRuntimeId(),binding.getFingerprint(),false); }
            else { nativeAdapter.stopProcess(binding.getRuntimeId(),binding.getFingerprint()); }
            log.info("Runtime stop requested: config={}, type={}, id={}",configId,binding.getType(),binding.getRuntimeId());
            return status(configId);
        } catch (Exception ex) { throw conflict(ex); }
    }

    /**
     * 仅移除绑定，绝不停止实例。
     * @param configId 项目 ID
     */
    public synchronized void unbind(Long configId) { requireConfig(configId);requireStore();save(configId,null); }

    private RuntimeNativeAdapter.Identity identity(String type,String id) throws Exception {
        if (RUNTIME_VALUE_243_13.equals(type)) { return nativeAdapter.process(id); }
        if (RUNTIME_VALUE_244_13.equals(type)) { return nativeAdapter.container(id); }
        throw new IllegalArgumentException("运行类型必须是 PROCESS 或 CONTAINER");
    }

    private DeployConfig requireConfig(Long id) {
        DeployConfig config = configService.getConfigById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"项目不存在"));
        if (!RUNTIME_VALUE_250_14.equals(config.getDeployType())) { throw new IllegalArgumentException(RUNTIME_VALUE_250_93); }
        if (PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())) { throw new IllegalArgumentException(RUNTIME_VALUE_251_118); }
        return config;
    }

    private Binding requireBinding(Long id) {
        Binding binding = bindings.get(id.toString());
        if (binding == null || binding.getControlDisabledReason() != null) { throw new ResponseStatusException(HttpStatus.CONFLICT,RUNTIME_VALUE_257_132); }
        return binding;
    }

    private void requireStore() { if (storeError != null) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,storeError); } }
    private void assertUnique(Long configId,String type,String runtimeId) {
        for (Map.Entry<String,Binding> entry : bindings.entrySet()) {
            Binding other = entry.getValue();
            if (!entry.getKey().equals(configId.toString()) && type.equals(other.getType()) && runtimeId.equals(other.getRuntimeId())) {
                throw new IllegalArgumentException("该实例已绑定其他项目，请先解除原绑定");
            }
        }
    }

    private void save(Long configId,Binding binding) {
        Map<String,Binding> next = new LinkedHashMap<>(bindings);
        if (binding == null) { next.remove(configId.toString()); } else { next.put(configId.toString(),binding); }
        Path temp = null;
        try {
            Files.createDirectories(store.getParent());
            temp=Files.createTempFile(store.getParent(),"runtime-", ".tmp");
            try { Files.setPosixFilePermissions(temp,PosixFilePermissions.fromString("rw-------")); }
            catch (UnsupportedOperationException ignored) { /* Windows uses inherited directory ACLs. */ }
            Store payload = new Store();payload.setBindings(next);
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(),payload);
            // Refuse non-atomic replacement: an old valid binding must survive failed saves.
            Files.move(temp,store,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            bindings.clear();bindings.putAll(next);
        } catch (Exception ex) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"运行绑定保存失败，未修改原绑定",ex); }
        finally { if (temp != null) { try { Files.deleteIfExists(temp); } catch (Exception ex) { log.warn(RUNTIME_VALUE_286_107,temp); } } }
    }

    private ProjectRuntimeStatus base(Binding binding) {
        ProjectRuntimeStatus status = new ProjectRuntimeStatus();status.setBound(true);status.setStartCommand(binding.getStartCommand());status.setHealthUrl(binding.getHealthUrl());status.setType(binding.getType());status.setRuntimeId(binding.getRuntimeId());status.setCheckedAt(System.currentTimeMillis());return status;
    }
    private ProjectRuntimeStatus unbound() {
        ProjectRuntimeStatus status = new ProjectRuntimeStatus();status.setState("UNBOUND");status.setHealth("UNKNOWN");status.setMessage("尚未绑定；部署输出唯一 PID 或容器 ID 后可自动绑定，也可手动绑定");status.setCheckedAt(System.currentTimeMillis());return status;
    }
    private boolean hasStartCommand(Binding binding) { return "PROCESS".equals(binding.getType()) && binding.getStartCommand()!=null && !binding.getStartCommand().trim().isEmpty(); }
    private String trim(String value) { return value == null ? "" : value.trim(); }
    private String safeMessage(Exception ex) { return ex.getMessage()==null ? ex.getClass().getSimpleName() : ex.getMessage(); }
    private ResponseStatusException conflict(Exception ex) { return ex instanceof ResponseStatusException ? (ResponseStatusException)ex : new ResponseStatusException(HttpStatus.CONFLICT,safeMessage(ex),ex); }
    private Path workingDirectory(DeployConfig config) {
        return config.getWorkingDirectory()==null || config.getWorkingDirectory().trim().isEmpty() ? null : Paths.get(config.getWorkingDirectory()).toAbsolutePath().normalize();
    }
    private List<String> shell(String executor,String command) {
        boolean windows=System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (RUNTIME_VALUE_304_13.equals(executor)) { throw new IllegalArgumentException(RUNTIME_VALUE_304_77); }
        if (RUNTIME_VALUE_305_13.equals(executor)) { return Arrays.asList(windows?RUNTIME_VALUE_305_69:RUNTIME_VALUE_305_76,RUNTIME_VALUE_305_88,command); }
        if (RUNTIME_VALUE_306_13.equals(executor)) { return Arrays.asList(windows?RUNTIME_VALUE_306_75:RUNTIME_VALUE_306_92,RUNTIME_VALUE_306_99,RUNTIME_VALUE_306_112,RUNTIME_VALUE_306_130,command); }
        if (windows || RUNTIME_VALUE_307_24.equals(executor)) { return Arrays.asList(RUNTIME_VALUE_307_71,RUNTIME_VALUE_307_81,command); }
        return Arrays.asList("/bin/sh","-c",command);
    }
    private void validateHealth(String value) {
        if (value==null || value.trim().isEmpty()) { return; }
        URI uri;
        try { uri=URI.create(value.trim()); } catch (IllegalArgumentException ex) { throw new IllegalArgumentException("健康检查 URL 无效",ex); }
        String host=uri.getHost();
        if (!Arrays.asList(RUNTIME_VALUE_315_28,RUNTIME_VALUE_315_35).contains(uri.getScheme()) || host==null || !Arrays.asList(RUNTIME_VALUE_315_102,RUNTIME_VALUE_315_114,RUNTIME_VALUE_315_126,RUNTIME_VALUE_315_134).contains(host.toLowerCase(Locale.ROOT)) || uri.getUserInfo()!=null || uri.getFragment()!=null) {
            throw new IllegalArgumentException("健康检查仅允许 http(s)://localhost、127.0.0.1 或 [::1]，不跟随跳转");
        }
    }
    private String httpHealth(String url) {
        HttpURLConnection connection=null;
        try {
            validateHealth(url);
            connection=(HttpURLConnection)URI.create(url).toURL().openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(1500);connection.setReadTimeout(1500);connection.setInstanceFollowRedirects(false);
            int code=connection.getResponseCode();
            if (code<RUNTIME_VALUE_326_22 || code>=RUNTIME_VALUE_326_35) { return RUNTIME_VALUE_343_97; }
            // A 2xx transport response is not enough for Actuator {status:DOWN}.
            try (InputStream input=connection.getInputStream()) {
                byte[] buffer=new byte[8193];int total=0;int read;
                long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while (total<buffer.length) {
                    long remaining=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
                    if (remaining<=0) { return "UNHEALTHY"; }
                    connection.setReadTimeout((int)Math.max(1,Math.min(1500,remaining)));
                    read=input.read(buffer,total,buffer.length-total);
                    if (read==-1) { break; }
                    total+=read;
                }
                if (total>RUNTIME_VALUE_339_27) { return RUNTIME_VALUE_343_97; }
                String body=new String(buffer,0,total,java.nio.charset.StandardCharsets.UTF_8).trim();
                if (body.startsWith(RUNTIME_VALUE_341_37)) {
                    String health=objectMapper.readTree(body).path("status").asText();
                    if (!health.isEmpty()) { return RUNTIME_VALUE_343_53.equalsIgnoreCase(health) ? RUNTIME_VALUE_343_85 : RUNTIME_VALUE_343_97; }
                }
                return "HEALTHY";
            }
        } catch (Exception ex) { return "UNHEALTHY"; }
        finally { if (connection!=null) { connection.disconnect(); } }
    }

    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 原子持久化的运行管理设置
     */
    @Data
    public static class Binding {
        private String type;
        private String runtimeId;
        private String fingerprint;
        private String startCommand;
        private String healthUrl;
        private boolean startUncertain;
        private String controlDisabledReason;
    }
    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 带版本的运行绑定文件
     */
    @Data
    public static class Store {
        private int version=1;
        private Map<String,Binding> bindings=new LinkedHashMap<>();
    }
}
