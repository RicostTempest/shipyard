package com.windsoft.shipyard.service;

import com.windsoft.shipyard.entity.UploadedFile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectRuntimeBindingRequest;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployConfig.DeployType;
import com.windsoft.shipyard.entity.DeployHistory;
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
 * @description 稳定运行目标关联、创建身份校验、启停与独立健康探针管理
 */
@Slf4j
@Service
public class ProjectRuntimeService {
    private static final String TYPE_CONTAINER = "CONTAINER";
    private static final String TYPE_DOCKER_RUN = "DOCKER_RUN";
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
    private static final String RUNTIME_VALUE_304_77 = "DIRECT 执行器不接受运行启动命令，请将服务执行器设为 BASH/CMD/POWERSHELL/AUTO";
    private static final String RUNTIME_VALUE_304_13 = "DIRECT";
    private static final String RUNTIME_VALUE_286_107 = "Could not remove runtime temp file {}";
    private static final String RUNTIME_VALUE_257_132 = "未识别到有效运行实例，启停已禁用；请先完成带 PID/容器标识的部署或验证绑定";
    private static final String RUNTIME_VALUE_251_118 = "平台自身请使用平台更新流程，禁止通过运行管理停止";
    private static final String RUNTIME_VALUE_250_93 = "前端静态文件配置不支持进程启停";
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
    private final ConsoleRelationalStore store;
    private final Map<String, Binding> bindings = new LinkedHashMap<>();
    private String storeError;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ProjectConsoleService console;
    @org.springframework.beans.factory.annotation.Autowired
    private FileManagerService fileManager;
    @org.springframework.beans.factory.annotation.Autowired
    private ProjectLogReader logReader;
    @org.springframework.beans.factory.annotation.Autowired
    private RuntimeArtifactService runtimeArtifacts;
    @org.springframework.beans.factory.annotation.Autowired
    private DeploymentAdmissionService admission;
    @org.springframework.beans.factory.annotation.Autowired
    private ProjectResourceStorage storage;

    /**
     * 创建运行管理服务。
     * @param configService 现有项目配置服务
     * @param nativeAdapter 操作系统进程与容器适配器
     * @param runner 有界运行命令执行器
     * @param parser 启动脚本输出解析器
     * @param objectMapper JSON 序列化组件
     * @param store 数据库关系存储
     */
    public ProjectRuntimeService(DeployConfigService configService, RuntimeNativeAdapter nativeAdapter,
            RuntimeCommandRunner runner, RuntimeOutputParser parser, ObjectMapper objectMapper,
            ConsoleRelationalStore store) {
        this.configService = configService; this.nativeAdapter = nativeAdapter; this.runner = runner;
        this.parser = parser; this.objectMapper = objectMapper; this.store = store;
    }

    /** 读取持久化绑定；文件损坏时禁用操作，不静默丢弃绑定。 */
    @PostConstruct
    public synchronized void load() {
        try { Map<String,Binding> saved=store.loadBindings();bindings.clear();bindings.putAll(saved);storeError=null; }
        catch (Exception ex) { storeError="运行绑定数据库无法读取，已禁用操作";log.error("Cannot read runtime binding database",ex); }
    }

    /**
     * 解析稳定运行目标并查询状态；仅自动接受具有本项目受管标签的重建容器，存在不等于业务健康。
     * @param configId 项目配置 ID
     * @return 运行状态、健康探针与最近一次成功使用的资源包
     */
    public synchronized ProjectRuntimeStatus status(Long configId) {
        DeployConfig config = requireConfig(configId); requireStore();
        ProjectRuntimeStatus status = inspectStatus(configId, config);
        Binding binding = bindings.get(configId.toString());
        DeployType type = DeployType.fromCode(config.getDeployType());
        if (type == DeployType.DOCKER_COMMAND) {
            boolean eligible = "UNBOUND".equals(status.getState()) || "STOPPED".equals(status.getState());
            status.setCanStart(eligible && !trim(config.getCommand()).isEmpty() && (binding == null || !binding.isStartUncertain()));
            status.setCanRestart(binding != null && TYPE_DOCKER_RUN.equals(binding.getType()) && status.isCanStop());
            if ("UNBOUND".equals(status.getState())) status.setMessage("启动后将自动关联容器");
            return status;
        }
        if (binding != null && TYPE_DOCKER_RUN.equals(binding.getType())) return status;
        DeployHistory current = runtimeArtifacts == null ? null : runtimeArtifacts.current(configId);
        String script = launchScript(configId);
        boolean configured = (!script.isEmpty() || !trim(config.getCommand()).isEmpty())
                && (binding == null || !binding.isStartUncertain());
        String state = status.getState();
        boolean canLaunch = configured && ("STOPPED".equals(state)
                || (isBuiltinLauncher(script) && ("UNBOUND".equals(state) || "DISABLED".equals(state))));
        boolean canReplace = configured && STATE_RUNNING.equals(state) && status.isCanStop();
        status.setCanSelectArtifact(supportsArtifactSelection(type) && (canLaunch || canReplace));
        if (current == null) return status;
        status.setArtifactFileId(current.getFileId());
        status.setArtifactName(current.getFile() == null ? current.getFileName() : current.getFile().getName());
        boolean available = runtimeArtifacts.isAvailable(current.getFile());
        status.setArtifactAvailable(available);
        status.setCanStart(available && canLaunch);
        status.setCanRestart(available && canReplace);
        return status;
    }

    private boolean supportsArtifactSelection(DeployType type) {
        return type == DeployType.BACKEND || type == DeployType.JAVA_SCRIPT || type == DeployType.PYTHON_SCRIPT;
    }

    private ProjectRuntimeStatus inspectStatus(Long configId, DeployConfig config) {
        Binding binding = bindings.get(configId.toString());
        if (binding == null || binding.getRuntimeId() == null && binding.getControlDisabledReason() == null) {
            ProjectRuntimeStatus empty = unbound();
            empty.setLogPath(console == null ? "" : console.logFile(configId));
            if (binding != null) { empty.setHealthUrl(binding.getHealthUrl()); }
            return empty;
        }
        ProjectRuntimeStatus status = base(binding);
        status.setLogPath(console == null ? "" : console.logFile(configId));
        if (binding.getControlDisabledReason() != null) {
            status.setBound(false); status.setRuntimeId(null); status.setState("DISABLED");
            status.setHealth("UNKNOWN"); status.setMessage(binding.getControlDisabledReason());
            return status;
        }
        try {
            RuntimeNativeAdapter.Identity current = identity(binding.getType(), binding.getRuntimeId());
            if (current == null) {
                status.setState("STOPPED"); status.setHealth("UNKNOWN");
                status.setMessage(isContainer(binding.getType()) ? "容器已不存在" : "进程已退出");
                status.setCanStart(hasStartCommand(binding) && !binding.isStartUncertain());
                if (binding.isStartUncertain()) { status.setMessage(RUNTIME_MESSAGE_5); }
                return status;
            }
            boolean sameIdentity = binding.getFingerprint().equals(current.getFingerprint());
            boolean ownedReplacement = TYPE_CONTAINER.equals(binding.getType())
                    && binding.getRuntimeId().equals(current.getContainerName())
                    && config.getCode() != null && config.getCode().equals(current.getManagedProject());
            if (!sameIdentity && !ownedReplacement) {
                status.setState("IDENTITY_MISMATCH"); status.setHealth("UNKNOWN");
                status.setMessage("实例身份已变化且无法验证服务归属，已禁止启停；请核实后重新关联"); return status;
            }
            String reference = containerReference(binding.getType(), binding.getRuntimeId(), current);
            if (!sameIdentity || !reference.equals(binding.getRuntimeId())) {
                assertUnique(configId, binding.getType(), reference);
                assertUnique(configId, binding.getType(), current.getId());
                Binding refreshed = objectMapper.convertValue(binding, Binding.class);
                refreshed.setRuntimeId(reference); refreshed.setFingerprint(current.getFingerprint());
                save(configId, refreshed); binding = refreshed;
            }
            status.setRuntimeId(current.getId()); status.setRuntimeReference(binding.getRuntimeId());
            status.setState(current.getState()); status.setHealth("RUNNING".equals(current.getState()) ? current.getHealth() : "UNKNOWN");
            status.setCanStart("STOPPED".equals(current.getState()) && isContainer(binding.getType()));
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
     * 验证并关联运行目标；容器保存稳定名称而非临时 ID，保留独立健康检测设置。
     * @param configId 项目 ID
     * @param request 绑定信息
     * @return 最新状态
     * @throws IllegalArgumentException 实例不存在、身份不符或参数非法
     */
    public synchronized ProjectRuntimeStatus bind(Long configId, ProjectRuntimeBindingRequest request) {
        requireConfig(configId); requireStore();
        String type = request.getType().trim().toUpperCase(Locale.ROOT);
        if (!TYPE_PROCESS.equals(type) && !TYPE_CONTAINER.equals(type)) throw new IllegalArgumentException("运行类型必须是 PROCESS 或 CONTAINER");
        String id = request.getRuntimeId().trim();
        if (TYPE_PROCESS.equals(type) && id.equals(java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split(PROCESS_NAME_SEPARATOR)[0])) { throw new IllegalArgumentException(RUNTIME_MESSAGE_1); }
        validateHealth(request.getHealthUrl());
        if (request.getStartCommand() != null && request.getStartCommand().contains(DEPLOY_ARGUMENT_PLACEHOLDER)) { throw new IllegalArgumentException(RUNTIME_VALUE_133_152); }
        try {
            RuntimeNativeAdapter.Identity identity = identity(type,id);
            if (identity == null) { throw new IllegalArgumentException(RUNTIME_VALUE_136_72); }
            String reference = containerReference(type, id, identity);
            assertUnique(configId,type,identity.getId()); assertUnique(configId,type,reference);
            Binding binding = new Binding(); binding.setType(type); binding.setRuntimeId(reference);
            binding.setFingerprint(identity.getFingerprint()); binding.setStartCommand(trim(request.getStartCommand()));
            Binding previous = bindings.get(configId.toString());
            binding.setHealthUrl(request.getHealthUrl() == null && previous != null
                    ? previous.getHealthUrl() : trim(request.getHealthUrl()));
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
            if (console != null && !console.command(configId).isEmpty()) { request.setStartCommand(console.command(configId)); }
            bind(configId,request);
        } catch (Exception ex) {
            disableControl(configId, "无法验证本次部署的运行实例，启停已禁用；请核实 PID 或容器标识后重新绑定");
            log.warn("Runtime auto-bind disabled for config {}: {}",configId,safeMessage(ex));
        }
    }

    /**
     * 记录当前资源包重启后的运行实例，优先复用已验证的稳定容器名称。
     * @param configId 项目 ID
     * @param output 重启命令输出
     */
    public synchronized void captureAfterRestart(Long configId, String output) {
        if (recoverStableContainer(configId)) {
            return;
        }
        capture(configId, output);
    }

    private boolean recoverStableContainer(Long configId) {
        try {
            DeployConfig config = requireConfig(configId); requireStore();
            Binding previous = bindings.get(configId.toString());
            if (previous == null || !TYPE_CONTAINER.equals(previous.getType())
                    || previous.getRuntimeId() == null || !isStableContainerName(previous.getRuntimeId())) {
                return false;
            }
            RuntimeNativeAdapter.Identity current = identity(previous.getType(), previous.getRuntimeId());
            if (current == null || !previous.getRuntimeId().equals(current.getContainerName())) {
                return false;
            }
            boolean sameIdentity = previous.getFingerprint() != null
                    && previous.getFingerprint().equals(current.getFingerprint());
            boolean ownedReplacement = config.getCode() != null
                    && config.getCode().equals(current.getManagedProject());
            if (!sameIdentity && !ownedReplacement) {
                return false;
            }
            Binding refreshed = objectMapper.convertValue(previous, Binding.class);
            refreshed.setRuntimeId(containerReference(previous.getType(), previous.getRuntimeId(), current));
            refreshed.setFingerprint(current.getFingerprint());
            refreshed.setStartUncertain(false);
            refreshed.setControlDisabledReason(null);
            save(configId, refreshed);
            return true;
        } catch (Exception ex) {
            log.debug("Unable to recover stable container binding after restart for config {}", configId, ex);
            return false;
        }
    }

    private boolean isStableContainerName(String value) {
        return value.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
                && !value.matches("[a-f0-9]{12,64}");
    }

    private void disableControl(Long configId, String reason) {
        Binding old = bindings.get(configId.toString());
        Binding disabled = old == null ? new Binding() : objectMapper.convertValue(old, Binding.class);
        if (TYPE_DOCKER_RUN.equals(disabled.getType())) disabled.setType(TYPE_CONTAINER);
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

    /** 从本地镜像创建默认使用 UTC+08:00 的后台容器并保存可验证的运行关联。
     * @param configId 服务配置 ID
     * @param command 一条 Docker 启动命令
     * @return Docker 确认的容器状态
     * @throws IllegalArgumentException 命令格式无效
     * @throws ResponseStatusException 实例已关联、操作冲突或 Docker 启动失败
     */
    public synchronized ProjectRuntimeStatus runDocker(Long configId, String command) {
        DeployConfig config = requireConfig(configId);
        requireStore();
        String ticket = admission.acquireExecution(configId);
        Path directory = null;
        Path cidFile = null;
        Path defaultsFile = null;
        try {
            Binding previous = bindings.get(configId.toString());
            if (previous != null && previous.getRuntimeId() != null
                    && identity(previous.getType(), previous.getRuntimeId()) != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此服务已有运行关联，请先停止并解除关联，再创建新容器");
            }
            directory = storage.staging();
            cidFile = directory.resolve("container.cid");
            defaultsFile = directory.resolve("defaults.env");
            List<String> arguments = DockerRunCommand.arguments(command, configId, cidFile, defaultsFile);
            DockerRunCommand.writeDefaultEnvironment(defaultsFile);
            RuntimeCommandRunner.Result result;
            try {
                result = runner.run(arguments, workingDirectory(config), 30);
            } catch (IllegalStateException ex) {
                if (Files.isRegularFile(cidFile) && Files.size(cidFile) > 0) bindCreatedContainer(configId, previous, cidFile);
                throw ex;
            }
            boolean hasId = Files.isRegularFile(cidFile) && Files.size(cidFile) > 0;
            if (hasId) bindCreatedContainer(configId, previous, cidFile);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("Docker 启动失败：" + result.getOutput().trim());
            }
            if (!hasId) throw new IllegalStateException("Docker 未返回容器 ID，请检查容器后手动关联");
            return status(configId);
        } catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw conflict(ex); }
        finally {
            try {
                if (cidFile != null) Files.deleteIfExists(cidFile);
                if (defaultsFile != null) Files.deleteIfExists(defaultsFile);
                if (directory != null) Files.deleteIfExists(directory);
            } catch (java.io.IOException ex) { log.warn("Could not remove Docker launch staging: {}", directory, ex); }
            finally { admission.release(ticket); }
        }
    }

    private void bindCreatedContainer(Long configId, Binding previous, Path cidFile) throws Exception {
        bindCreatedContainer(configId, previous, cidFile, null);
    }

    private void bindCreatedContainer(Long configId, Binding previous, Path cidFile, String launchFingerprint) throws Exception {
        String id = new String(Files.readAllBytes(cidFile), java.nio.charset.StandardCharsets.UTF_8).trim();
        if (!id.matches("[a-f0-9]{64}")) throw new IllegalStateException("Docker 返回的容器 ID 无效，请检查容器后手动关联");
        RuntimeNativeAdapter.Identity created = nativeAdapter.container(id);
        if (created == null) throw new IllegalStateException("Docker 已返回容器 ID，但无法读取新容器：" + id);
        String reference = containerReference(TYPE_DOCKER_RUN, id, created);
        assertUnique(configId, TYPE_DOCKER_RUN, reference);
        assertUnique(configId, TYPE_DOCKER_RUN, id);
        Binding binding = new Binding();
        binding.setType(TYPE_DOCKER_RUN);
        binding.setRuntimeId(reference);
        binding.setFingerprint(created.getFingerprint());
        binding.setStartCommand(launchFingerprint);
        if (previous != null) binding.setHealthUrl(previous.getHealthUrl());
        try { save(configId, binding); }
        catch (ResponseStatusException ex) {
            throw new ResponseStatusException(ex.getStatus(), "Docker 已创建容器 " + id + "，保存运行关联失败；请核查后手动关联", ex);
        }
    }

    /**
     * 重启无需进入资源包队列的命令服务。
     * @param configId 项目 ID
     * @return 已刷新的实例状态，仍需提交资源包重启任务时为空
     * @throws ResponseStatusException 当前实例身份或状态不允许重启
     */
    public synchronized ProjectRuntimeStatus restartConfigured(Long configId) {
        DeployConfig config = requireConfig(configId);
        if (DeployType.DOCKER_COMMAND != DeployType.fromCode(config.getDeployType())) return null;
        return executeConfigured(config, true);
    }

    private ProjectRuntimeStatus executeConfigured(DeployConfig config, boolean restart) {
        Long configId = config.getId();
        String ticket = admission.acquireExecution(configId);
        try {
            ProjectRuntimeStatus current = status(configId);
            if (!restart && STATE_RUNNING.equals(current.getState())) return current;
            if (restart ? !current.isCanRestart() : !current.isCanStart()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "当前状态无法执行启动命令，请检查资源包和运行实例");
            }
            Binding previous = bindings.get(configId.toString());
            DockerLaunch launch = dockerLaunch(config);
            if (previous != null && TYPE_DOCKER_RUN.equals(previous.getType())
                    && (current.isCanStop() || current.getRuntimeId() != null && current.isCanStart()
                            && nativeAdapter.container(current.getRuntimeId()) != null)) {
                if (launch.fingerprint.equals(previous.getStartCommand())) {
                    if (restart) stopManagedInstance(configId, previous);
                    nativeAdapter.controlContainer(current.getRuntimeId(), previous.getFingerprint(), true);
                    return status(configId);
                }
            }
            return launchDocker(config, previous, launch);
        } catch (Exception ex) {
            throw conflict(ex);
        } finally {
            admission.release(ticket);
        }
    }

    private ProjectRuntimeStatus launchDocker(DeployConfig config, Binding previous, DockerLaunch launch) throws Exception {
        Long id = config.getId();
        Path directory = Paths.get(config.getDeployPath()).toAbsolutePath().normalize();
        Files.createDirectories(directory);
        Path staging = storage.staging();
        Path cidFile = staging.resolve("container.cid");
        Path defaultsFile = staging.resolve("defaults.env");
        try {
            DockerRunCommand.writeDefaultEnvironment(defaultsFile);
            RuntimeNativeAdapter.Identity stopped = stopManagedInstance(id, previous);
            RuntimeNativeAdapter.Identity replaced = stopped != null && TYPE_DOCKER_RUN.equals(previous.getType()) ? stopped : null;
            replaceDocker(config, previous, replaced, launch.arguments(id, cidFile, defaultsFile), directory, cidFile, launch.fingerprint);
            return status(id);
        } finally {
            try {
                Files.deleteIfExists(cidFile);
                Files.deleteIfExists(defaultsFile);
                Files.deleteIfExists(staging);
            } catch (java.io.IOException ex) {
                log.warn("Could not remove Docker launch staging: {}", staging, ex);
            }
        }
    }

    private RuntimeNativeAdapter.Identity stopManagedInstance(Long configId, Binding previous) throws Exception {
        if (previous == null) return null;
        if (previous.getControlDisabledReason() != null || previous.isStartUncertain()) {
            throw new IllegalStateException("上次启动结果未核实，请检查实例后重新关联或解除关联");
        }
        if (previous.getRuntimeId() == null) return null;
        RuntimeNativeAdapter.Identity live = identity(previous.getType(), previous.getRuntimeId());
        if (live == null) return null;
        if (!live.getFingerprint().equals(previous.getFingerprint())) {
            throw new IllegalStateException("旧实例身份已变化，请核实后重新关联");
        }
        if ("STOPPED".equals(live.getState())) return live;
        stop(configId);
        try {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            do {
                live = identity(previous.getType(), previous.getRuntimeId());
                if (live == null) return null;
                if (!live.getFingerprint().equals(previous.getFingerprint())) {
                    throw new IllegalStateException("旧实例身份已变化，请核实后重新关联");
                }
                if ("STOPPED".equals(live.getState())) return live;
                Thread.sleep(150);
            } while (System.nanoTime() < deadline);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        }
        throw new IllegalStateException("旧实例尚未退出，请稍后重新启动");
    }

    private void replaceDocker(DeployConfig config, Binding previous, RuntimeNativeAdapter.Identity replaced,
            List<String> arguments, Path directory, Path cidFile, String launchFingerprint) throws Exception {
        if (replaced != null) {
            String backupName = "shipyard-replaced-" + replaced.getId().substring(0, 32);
            renameContainer(replaced.getId(), backupName);
        }
        try {
            runManagedDocker(config, previous, arguments, directory, cidFile, launchFingerprint);
        } catch (Exception ex) {
            Binding latest = bindings.get(config.getId().toString());
            // A definitive failure without a new container can safely restore the previous name and binding.
            if (replaced != null && latest != null && latest.getRuntimeId() == null
                    && latest.getControlDisabledReason() == null) {
                try {
                    renameContainer(replaced.getId(), replaced.getContainerName());
                    save(config.getId(), previous);
                } catch (Exception restoreFailure) {
                    ex.addSuppressed(restoreFailure);
                    log.warn("Could not restore previous container {} for service {}", replaced.getId(), config.getId(), restoreFailure);
                }
            }
            throw ex;
        }
        if (replaced != null) {
            try {
                // Use the verified immutable ID, without force or volume removal.
                RuntimeCommandRunner.Result removed = runner.run(Arrays.asList("docker", "container", "rm", replaced.getId()), null, 15);
                if (removed.getExitCode() != 0) log.warn("Stopped container {} remains after successful replacement", replaced.getId());
            } catch (IllegalStateException ex) {
                log.warn("Stopped container {} remains after successful replacement", replaced.getId(), ex);
            }
        }
    }

    private void renameContainer(String id, String name) {
        RuntimeCommandRunner.Result result = runner.run(Arrays.asList("docker", "container", "rename", id, name), null, 15);
        if (result.getExitCode() != 0) throw new IllegalStateException("无法重命名旧容器以应用镜像更新，请核实容器名称和状态");
    }

    private void runManagedDocker(DeployConfig config, Binding previous, List<String> arguments, Path directory,
            Path cidFile, String launchFingerprint) throws Exception {
        Long id = config.getId();
        Binding pending = pendingCommand(previous);
        save(id, pending);
        RuntimeCommandRunner.Result result;
        try {
            result = runner.run(arguments, directory, 30);
        } finally {
            if (Files.isRegularFile(cidFile) && Files.size(cidFile) > 0) bindCreatedContainer(id, previous, cidFile, launchFingerprint);
        }
        if (result.getExitCode() != 0) {
            // A normal Docker failure without a created container can be retried after fixing the command.
            if (!Files.exists(cidFile)) {
                pending.setControlDisabledReason(null);
                save(id, pending);
            }
            throw new IllegalStateException("Docker 启动失败：" + result.getOutput().trim());
        }
        if (!Files.isRegularFile(cidFile) || Files.size(cidFile) == 0) {
            throw new IllegalStateException("Docker 未写入容器 ID，请检查实际状态后重新关联");
        }
        if (!STATE_RUNNING.equals(status(id).getState())) {
            throw new IllegalStateException("新容器未保持运行，请检查容器状态及日志");
        }
    }

    private DockerLaunch dockerLaunch(DeployConfig config) throws Exception {
        DockerRunCommand.Options options = DockerRunCommand.parse(config.getCommand());
        RuntimeCommandRunner.Result inspect = runner.run(Arrays.asList("docker", "image", "inspect", "--format", "{{.Id}}",
                options.getImage()), null, 10);
        String imageId = inspect.getOutput().trim();
        if (inspect.getExitCode() != 0 || !imageId.matches("sha256:[a-f0-9]{64}")) {
            throw new IllegalStateException("本机缺少可用镜像 " + options.getImage() + "，请先在镜像仓库导入或更新");
        }
        Map<String, String> variables = console == null ? java.util.Collections.emptyMap() : console.dockerEnvironment(config.getId());
        return new DockerLaunch(options, imageId, variables, launchFingerprint(config, imageId, variables));
    }

    private String launchFingerprint(DeployConfig config, String imageId, Map<String, String> variables) throws Exception {
        byte[] value = objectMapper.writeValueAsBytes(Arrays.asList(config.getCommand(), imageId, variables,
                DockerRunCommand.DEFAULT_TIMEZONE_ENV));
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(value);
        return java.util.Base64.getEncoder().encodeToString(hash);
    }

    private static final class DockerLaunch {
        private final DockerRunCommand.Options options;
        private final String imageId;
        private final Map<String, String> variables;
        private final String fingerprint;

        private DockerLaunch(DockerRunCommand.Options options, String imageId, Map<String, String> variables, String fingerprint) {
            this.options = options;
            this.imageId = imageId;
            this.variables = variables;
            this.fingerprint = fingerprint;
        }

        private List<String> arguments(Long id, Path cidFile, Path defaultsFile) {
            List<String> result = DockerRunCommand.managedArguments(id, cidFile, defaultsFile);
            variables.forEach((key, value) -> result.add("--env=" + key + "=" + value));
            result.addAll(options.getFlags());
            result.add(imageId);
            result.addAll(options.getArgs());
            return result;
        }
    }

    private Binding pendingCommand(Binding previous) {
        Binding pending = new Binding();
        if (previous != null) pending.setHealthUrl(previous.getHealthUrl());
        pending.setControlDisabledReason("启动结果尚未验证，启停已禁用；核实实例后重新关联或解除关联");
        return pending;
    }

    /**
     * 启动已配置命令或没有成功部署资源包的旧项目绑定实例。
     * @param configId 项目 ID
     * @return 刷新后的状态
     * @throws ResponseStatusException 项目需要通过资源包任务启动或无法验证实例
     */
    public synchronized ProjectRuntimeStatus start(Long configId) {
        DeployConfig config = requireConfig(configId); requireStore();
        if (DeployType.DOCKER_COMMAND == DeployType.fromCode(config.getDeployType())) return executeConfigured(config, false);
        ProjectRuntimeStatus before = status(configId);
        if (RUNTIME_VALUE_195_13.equals(before.getState())) { return before; }
        if (before.getArtifactFileId() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此服务请使用当前资源包启动");
        }
        Binding binding = requireBinding(configId);
        if (!before.isCanStart()) { throw new ResponseStatusException(HttpStatus.CONFLICT,RUNTIME_VALUE_196_91); }
        try {
            if (isContainer(binding.getType())) { nativeAdapter.controlContainer(before.getRuntimeId(),binding.getFingerprint(),true); }
            else {
                Binding pending=objectMapper.convertValue(binding,Binding.class);
                pending.setStartUncertain(true);
                pending.setControlDisabledReason("启动结果尚未取得有效 PID，启停已禁用；核实实例后重新绑定");
                save(configId,pending);
                RuntimeCommandRunner.Result result = console == null
                        ? runner.run(shell(config.getCommandExecutor(),binding.getStartCommand()),workingDirectory(config),45)
                        : runner.run(shell(!console.command(configId).isEmpty() ? "BASH" : config.getCommandExecutor(),binding.getStartCommand()),workingDirectory(config),45,console.environment(configId,null));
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
     * 核对项目是否可使用最近部署资源包启动或重启。
     * @param configId 项目主键
     * @param restart 是否允许替换运行中的实例
     * @return 当前可运行的资源包主键
     * @throws ResponseStatusException 缺少资源包、命令或可信的运行状态
     */
    public synchronized Long artifactForLaunch(Long configId, boolean restart) {
        ProjectRuntimeStatus current = status(configId);
        if (current.getArtifactFileId() == null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "服务尚无成功部署的资源包");
        if (!current.isArtifactAvailable())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前资源包已不可读取，请重新发布");
        if (!current.isCanStart() && !(restart && current.isCanRestart()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前状态无法使用资源包启动，请核查运行实例及服务启动配置");
        return current.getArtifactFileId();
    }

    /**
     * 列出可用于启动指定服务的资源包。
     *
     * @param configId 服务配置主键
     * @return 同服务下可读取的资源包
     */
    public synchronized List<UploadedFile> launchArtifacts(Long configId) {
        DeployConfig config = requireConfig(configId);
        return supportsArtifactSelection(DeployType.fromCode(config.getDeployType()))
                ? runtimeArtifacts.availableFor(configId) : java.util.Collections.emptyList();
    }

    /**
     * 检查所选包仍然可用，并确认允许启动或安全替换当前实例。
     *
     * @param configId 服务配置主键
     * @param fileId 选择的资源包主键
     * @throws ResponseStatusException 资源不可读、归属错误或实例无法控制时抛出
     */
    public synchronized void validateSelectedArtifact(Long configId, Long fileId) {
        requireSelectedArtifact(configId, fileId);
    }

    /**
     * 在执行选包任务前重新验证，并按现有脚本规则处理旧实例。
     *
     * @param configId 服务配置主键
     * @param fileId 入队时选择的资源包
     * @throws ResponseStatusException 资源或运行状态发生变化时抛出
     */
    public synchronized void prepareSelectedArtifact(Long configId, Long fileId) {
        ProjectRuntimeStatus current = requireSelectedArtifact(configId, fileId);
        if (STATE_RUNNING.equals(current.getState()) && !isBuiltinLauncher(launchScript(configId))) {
            stopBeforeArtifactLaunch(configId);
        }
    }

    /**
     * 确认所选资源包启动后已关联运行中的实例。
     *
     * @param configId 服务配置主键
     * @throws ResponseStatusException 未确认实例运行或已配置的探针异常时抛出
     */
    public synchronized void verifySelectedArtifactStarted(Long configId) {
        ProjectRuntimeStatus current = status(configId);
        if (!STATE_RUNNING.equals(current.getState()) || RUNTIME_VALUE_343_97.equals(current.getHealth())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "未确认所选资源包已正常启动，请核查服务运行状态");
        }
    }

    private ProjectRuntimeStatus requireSelectedArtifact(Long configId, Long fileId) {
        ProjectRuntimeStatus current = status(configId);
        if (!current.isCanSelectArtifact())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前状态无法使用资源包启动，请核查运行实例及服务启动配置");
        if (!runtimeArtifacts.availableFor(configId, fileId))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "所选资源包不属于当前服务或已无法读取，请重新选择");
        return current;
    }

    /**
     * 实际执行前核对资源包，并为旧版自定义脚本停止已验证的旧实例。
     * @param configId 项目主键
     * @param fileId 入队时确认的资源包
     * @param restart 是否重启
     * @throws ResponseStatusException 资源包已经切换或旧实例未能安全退出
     */
    public synchronized void prepareArtifactLaunch(Long configId, Long fileId, boolean restart) {
        if (!fileId.equals(artifactForLaunch(configId, restart)))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "服务当前资源包已变更，请刷新后重新操作");
        // Built-in launchers prepare the replacement first and handle the existing instance themselves.
        if (!restart || isBuiltinLauncher(launchScript(configId))) return;
        ProjectRuntimeStatus before = status(configId);
        if (!fileId.equals(before.getArtifactFileId()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "服务当前资源包已变更，请刷新后重新操作");
        if (before.isCanStart()) return;
        if (!before.isCanRestart())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "旧实例状态已变化，请核查后重新操作");
        stopBeforeArtifactLaunch(configId);
    }

    private void stopBeforeArtifactLaunch(Long configId) {
        try {
            stop(configId);
            Binding previous = requireBinding(configId);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            do {
                RuntimeNativeAdapter.Identity live = identity(previous.getType(), previous.getRuntimeId());
                if (live == null) return;
                if (!previous.getFingerprint().equals(live.getFingerprint()))
                    throw new IllegalStateException("旧实例身份已变化，请核查后重新启动");
                if ("STOPPED".equals(live.getState())) return;
                Thread.sleep(150);
            } while (System.nanoTime() < deadline);
            throw new IllegalStateException("旧实例尚未退出，请稍后重新启动");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw conflict(ex);
        } catch (Exception ex) {
            throw conflict(ex);
        }
    }

    private String launchScript(Long configId) {
        return console == null ? "" : trim(console.profile(configId).getScript());
    }

    /**
     * 读取内置原生 Java 启动脚本使用的本机健康检查地址。
     * @param configId 项目主键
     * @return 已配置的本机探针地址，未配置或其他启动方式时返回空字符串
     */
    public synchronized String nativeJavaHealthUrl(Long configId) {
        Binding binding = bindings.get(configId.toString());
        return binding != null && "shipyard-java-start.sh".equals(launchScript(configId))
                ? trim(binding.getHealthUrl()) : "";
    }

    private boolean isBuiltinLauncher(String script) {
        return "shipyard-java-start.sh".equals(script) || "shipyard-python-start.sh".equals(script);
    }

    /**
     * 停止当前绑定实例，不按名称批量查杀，不强制终止或删除容器。
     * @param configId 项目 ID
     * @return 最新状态，进程退出未完成时如实返回运行中
     */
    public synchronized ProjectRuntimeStatus stop(Long configId) {
        requireConfig(configId);requireStore();
        requireBinding(configId);
        ProjectRuntimeStatus before = status(configId);
        Binding binding = requireBinding(configId);
        if (RUNTIME_VALUE_226_13.equals(before.getState())) { return before; }
        if (!before.isCanStop()) { throw new ResponseStatusException(HttpStatus.CONFLICT,RUNTIME_VALUE_227_90); }
        try {
            if (isContainer(binding.getType())) { nativeAdapter.controlContainer(before.getRuntimeId(),binding.getFingerprint(),false); }
            else { nativeAdapter.stopProcess(binding.getRuntimeId(),binding.getFingerprint()); }
            log.info("Runtime stop requested: config={}, type={}, id={}",configId,binding.getType(),binding.getRuntimeId());
            return status(configId);
        } catch (Exception ex) { throw conflict(ex); }
    }

    /**
     * 仅移除运行关联并保留项目健康探针，绝不停止实例。
     * @param configId 项目 ID
     */
    public synchronized void unbind(Long configId) {
        requireConfig(configId); requireStore();
        Binding old = bindings.get(configId.toString());
        if (old != null && old.getHealthUrl() != null && !old.getHealthUrl().isEmpty()) {
            Binding probe = new Binding(); probe.setHealthUrl(old.getHealthUrl()); save(configId, probe);
        } else { save(configId, null); }
    }

    /**
     * 单独保存项目业务健康探针，不要求重新绑定 PID 或容器，也不触发实例启停。
     * @param configId 项目配置 ID
     * @param healthUrl 本机 HTTP(S) 健康地址，空值表示使用容器自带探针
     * @return 保留现有运行关联的最新状态
     * @throws IllegalArgumentException 地址不符合本机安全限制时抛出
     */
    public synchronized ProjectRuntimeStatus configureHealth(Long configId, String healthUrl) {
        requireConfig(configId); requireStore(); validateHealth(healthUrl);
        Binding previous = bindings.get(configId.toString());
        Binding next = previous == null ? new Binding() : objectMapper.convertValue(previous, Binding.class);
        next.setHealthUrl(trim(healthUrl)); save(configId, next);
        return status(configId);
    }

    /**
     * 返回项目绑定文件日志；未绑定文件时安全解析当前容器日志，兼容已停止容器。
     * @param configId 项目配置 ID
     * @return 最近 100 行日志快照
     * @throws ResponseStatusException 无日志来源或实例身份不可验证时抛出
     */
    public com.windsoft.shipyard.dto.LogTailSnapshot logs(Long configId) {
        DeployConfig config = configService.getConfigById(configId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "服务不存在"));
        String path = console == null ? "" : console.logFile(configId);
        if (!path.isEmpty()) { return fileManager.tail(path); }
        ProjectRuntimeStatus current = status(configId);
        Binding binding = logBinding(configId);
        boolean readableState = "RUNNING".equals(current.getState()) || "STOPPED".equals(current.getState());
        boolean safeContainer = TYPE_CONTAINER.equals(current.getType()) && current.isBound() && readableState;
        if (!safeContainer) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请在服务设置中绑定日志文件；容器服务关联后可直接查看容器日志");
        }
        try {
            String output = nativeAdapter.logs(current.getRuntimeId(), binding.getFingerprint());
            return new com.windsoft.shipyard.dto.LogTailSnapshot(config.getName(), current.getRuntimeReference(), "CONTAINER", output, false, System.currentTimeMillis());
        } catch (Exception ex) { throw conflict(ex); }
    }

    /**
     * 保存独立检测与日志配置，不修改实例关联或触发启停。
     * @param configId 项目配置 ID
     * @param request 检测地址和可选日志路径
     * @return 最新运行状态
     */
    public synchronized ProjectRuntimeStatus configureMonitoring(Long configId, com.windsoft.shipyard.dto.ProjectHealthCheckRequest request) {
        requireConfig(configId); requireStore(); validateHealth(request.getHealthUrl());
        if (request.getLogPath() != null) { console.logFile(configId, request.getLogPath()); }
        return configureHealth(configId, request.getHealthUrl());
    }

    /**
     * 按时间窗口读取云端已配置的文件或可验证容器日志，不执行用户命令。
     * @param configId 项目配置主键
     * @param query 带时区时间范围、行数及快照游标
     * @return 带覆盖范围和警告的日志分页
     * @throws ResponseStatusException 项目不存在、无日志来源或容器读取失败时抛出
     */
    public com.windsoft.shipyard.dto.ProjectLogPage queryLogs(Long configId, com.windsoft.shipyard.dto.ProjectLogQuery query) {
        logReader.validate(query);
        requireConfig(configId);
        String path = console == null ? "" : console.logFile(configId);
        if (!path.isEmpty()) { return logReader.file(path, String.valueOf(configId), query); }
        ProjectRuntimeStatus current = status(configId);
        if (!TYPE_CONTAINER.equals(current.getType()) || !current.isBound()
                || !("RUNNING".equals(current.getState()) || "STOPPED".equals(current.getState()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先为云端服务绑定日志文件或可验证容器");
        }
        Binding binding = logBinding(configId);
        try {
            String output = nativeAdapter.logs(current.getRuntimeId(), binding.getFingerprint(), query.getSince(), query.getUntil());
            return logReader.text(output, configId + ":" + current.getRuntimeId(), query);
        } catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw conflict(ex); }
    }

    private synchronized Binding logBinding(Long configId) {
        return objectMapper.convertValue(requireBinding(configId), Binding.class);
    }

    private String containerReference(String type, String requested, RuntimeNativeAdapter.Identity current) {
        if (!isContainer(type)) { return current.getId(); }
        String name = current.getContainerName();
        if (name != null && name.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
                && (!TYPE_DOCKER_RUN.equals(type) || !name.matches("[a-f0-9]{12,64}"))) { return name; }
        return requested.matches("[a-f0-9]{12,64}") ? current.getId() : requested;
    }

    private RuntimeNativeAdapter.Identity identity(String type,String id) throws Exception {
        if (RUNTIME_VALUE_243_13.equals(type)) { return nativeAdapter.process(id); }
        if (isContainer(type)) { return nativeAdapter.container(id); }
        throw new IllegalArgumentException("运行类型必须是 PROCESS 或 CONTAINER");
    }

    private DeployConfig requireConfig(Long id) {
        DeployConfig config = configService.getConfigById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"服务不存在"));
        if (DeployType.FREE_SCRIPT == DeployType.fromCode(config.getDeployType())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "自由脚本服务由用户维护运行状态和启停");
        }
        if (DeployType.FRONTEND == DeployType.fromCode(config.getDeployType())) { throw new IllegalArgumentException(RUNTIME_VALUE_250_93); }
        if (PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())) { throw new IllegalArgumentException(RUNTIME_VALUE_251_118); }
        return config;
    }

    private Binding requireBinding(Long id) {
        Binding binding = bindings.get(id.toString());
        if (binding == null || binding.getControlDisabledReason() != null) { throw new ResponseStatusException(HttpStatus.CONFLICT,RUNTIME_VALUE_257_132); }
        return binding;
    }

    private void requireStore() { if (storeError != null) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,storeError); } }
    private boolean isContainer(String type) { return TYPE_CONTAINER.equals(type) || TYPE_DOCKER_RUN.equals(type); }
    private void assertUnique(Long configId,String type,String runtimeId) {
        for (Map.Entry<String,Binding> entry : bindings.entrySet()) {
            Binding other = entry.getValue();
            boolean sameId = runtimeId.equals(other.getRuntimeId())
                    || isContainer(type) && other.getFingerprint() != null
                    && other.getFingerprint().startsWith(runtimeId + "|");
            boolean sameType = type.equals(other.getType()) || isContainer(type) && isContainer(other.getType());
            if (!entry.getKey().equals(configId.toString()) && sameType && sameId) {
                throw new IllegalArgumentException("该实例已绑定其他服务，请先解除原绑定");
            }
        }
    }

    private void save(Long configId,Binding binding) {
        Map<String,Binding> next = new LinkedHashMap<>(bindings);
        if (binding == null) { next.remove(configId.toString()); } else { next.put(configId.toString(),binding); }
        try { store.saveBindings(next);bindings.clear();bindings.putAll(next); }
        catch (Exception ex) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"运行绑定事务保存失败，未修改原绑定",ex); }
    }

    private ProjectRuntimeStatus base(Binding binding) {
        ProjectRuntimeStatus status = new ProjectRuntimeStatus();status.setBound(true);status.setStartCommand(TYPE_DOCKER_RUN.equals(binding.getType()) ? null : binding.getStartCommand());status.setHealthUrl(binding.getHealthUrl());status.setType(isContainer(binding.getType()) ? TYPE_CONTAINER : binding.getType());status.setRuntimeId(binding.getRuntimeId());status.setRuntimeReference(binding.getRuntimeId());status.setCheckedAt(System.currentTimeMillis());return status;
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
