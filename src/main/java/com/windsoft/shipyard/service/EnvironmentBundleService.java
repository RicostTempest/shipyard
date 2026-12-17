package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 环境 ZIP 的校验、异步打包与按依赖顺序导入
 */
@Service
@RequiredArgsConstructor
public class EnvironmentBundleService {
    private static final String MANIFEST = "shipyard-environment.json";
    private static final String FORMAT = "shipyard-environment";
    private static final long MAX_BYTES = 4L * 1024 * 1024 * 1024;
    private static final int MAX_JOBS = 6;
    private static final ClassPathResource DOCKER_SCRIPT = new ClassPathResource("static/console/shipyard-docker.sh");
    private final ObjectMapper mapper;
    private final ProjectResourceStorage storage;
    private final PythonBaseImageService images;
    private final ProjectConsoleService console;
    private final PlatformBuildInformation build;
    private final PlatformUpdateApplicationService update;
    private final PlatformUpdateSettingsService updateSettings;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(work -> {
        Thread worker = new Thread(work, "environment-bundles");
        worker.setDaemon(true);
        return worker;
    });

    /** 启动所选环境组件的 ZIP 打包任务。
     * @param selection 组件 ID 到镜像引用的映射
     * @param owner 当前账号
     * @param admin 是否具备平台 JAR 的自更新权限
     * @return 后台任务快照
     * @throws IOException 无法建立暂存目录
     */
    public synchronized Map<String, Object> export(Map<String, String> selection, String owner, boolean admin) throws IOException {
        if (selection.isEmpty()) throw new IllegalArgumentException("至少勾选一个组件");
        for (String key : selection.keySet()) Component.byId(key);
        Job job = reserve(owner, "EXPORT", "PACKING");
        try {
            for (Component component : Component.values()) {
                if (!selection.containsKey(component.id)) continue;
                requirePermission(component, admin);
                Part part = new Part(component);
                if (component.image) part.image = imageReference(selection.get(component.id));
                job.parts.put(component, part);
            }
            executor.execute(() -> run(job, () -> pack(job)));
        } catch (RuntimeException error) {
            jobs.remove(job.id);
            purge(job);
            throw error;
        }
        return snapshot(job);
    }

    /** 暂存 ZIP 并校验清单及全部组件，等待用户确认。
     * @param file 上传的标准环境 ZIP
     * @param owner 当前账号
     * @param admin 是否具备平台 JAR 的自更新权限
     * @return 校验任务快照
     * @throws IOException 无法暂存 ZIP
     */
    public synchronized Map<String, Object> preview(MultipartFile file, String owner, boolean admin) throws IOException {
        return preview(file, owner, admin, null);
    }

    /** 暂存环境 ZIP，校验有明确范围的卡片导入或整个环境包。
     * @param file 上传的标准环境 ZIP
     * @param owner 当前账号
     * @param admin 是否具备平台 JAR 的自更新权限
     * @param component 卡片组件标识，留空校验整包
     * @return 校验任务快照
     * @throws IOException 无法暂存 ZIP
     * @throws IllegalArgumentException 文件或组件无效
     */
    public synchronized Map<String, Object> preview(MultipartFile file, String owner, boolean admin, String component) throws IOException {
        Component scope = component == null ? null : Component.byId(component);
        if (scope != null && scope != Component.ROOTS && scope != Component.DOCKER) {
            throw new IllegalArgumentException("此组件请使用所在卡片的专用导入入口");
        }
        if (file.isEmpty() || file.getSize() > MAX_BYTES || file.getOriginalFilename() == null
                || !file.getOriginalFilename().toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
            throw new IllegalArgumentException("请选择非空的环境 ZIP，最大 4 GB");
        }
        Job job = reserve(owner, "IMPORT", "VALIDATING");
        job.importScope = scope;
        try {
            file.transferTo(job.archive().toFile());
            executor.execute(() -> run(job, () -> unpack(job, admin, scope)));
        } catch (IOException | RuntimeException error) {
            jobs.remove(job.id);
            purge(job);
            throw error;
        }
        return snapshot(job);
    }

    /** 应用已校验环境包，镜像和目录就绪后才提交平台自更新。
     * @param id 导入任务 ID
     * @param owner 当前账号
     * @param admin 是否具备平台 JAR 的自更新权限
     * @param roots 工作目录的目标路径
     * @return 导入任务快照
     */
    public synchronized Map<String, Object> apply(String id, String owner, boolean admin, ProjectConsoleSettings roots) {
        Job job = require(id, owner);
        if (!"READY".equals(job.state)) throw new IllegalArgumentException("环境包尚未通过校验或已经执行");
        requireIdle();
        if (job.parts.containsKey(Component.PLATFORM)) {
            requirePermission(Component.PLATFORM, admin);
            Map<String, Object> availability = update.status();
            if (!Boolean.TRUE.equals(availability.get("configured")) || !Boolean.TRUE.equals(availability.get("updateAllowed"))) {
                throw new IllegalArgumentException("请先保存平台更新配置并等待发布任务结束，再导入平台 JAR");
            }
        }
        if ((job.parts.containsKey(Component.JAVA) || job.parts.containsKey(Component.PYTHON)) && !images.dockerAvailable()) {
            throw new IllegalArgumentException("平台尚无法连接 Docker。请先准备目标宿主机，再确认导入镜像");
        }
        validateImagePlatforms(job);
        ProjectConsoleSettings checked = job.parts.containsKey(Component.ROOTS) ? console.validateRoots(roots) : null;
        setState(job, "APPLYING", "正在按顺序导入组件");
        executor.execute(() -> run(job, () -> install(job, checked)));
        return snapshot(job);
    }

    /** 获取本账号环境包任务。
     * @param id 任务 ID
     * @param owner 当前账号
     * @return 任务阶段和各组件状态
     */
    public synchronized Map<String, Object> status(String id, String owner) { return snapshot(require(id, owner)); }

    /** 恢复当前账号最近的环境包任务。
     * @param owner 当前账号
     * @return 最新任务，没有时返回空值
     */
    public synchronized Map<String, Object> latest(String owner) {
        prune();
        Job latest = null;
        for (Job job : jobs.values()) if (job.owner.equals(owner)) latest = job;
        return latest == null ? null : snapshot(latest);
    }

    /** 定位打包完成的 ZIP。
     * @param id 导出任务 ID
     * @param owner 当前账号
     * @return ZIP 文件路径
     */
    public synchronized Path download(String id, String owner) {
        Job job = require(id, owner);
        if (!"EXPORT".equals(job.operation) || !"SUCCESS".equals(job.state) || !Files.isRegularFile(job.archive())) {
            throw new IllegalArgumentException("环境 ZIP 尚未准备好或已过期");
        }
        return job.archive();
    }

    /** 查询当前平台是否带有宿主机安装脚本。
     * @return 构建产物中的安装脚本可读取时为真
     */
    public boolean dockerInstallerAvailable() { return DOCKER_SCRIPT.exists(); }

    /** 定位已校验的安装脚本附件，供宿主机管理员另行运行。
     * @param id 环境包 ID
     * @param owner 当前账号
     * @return 校验通过的安装脚本
     */
    public synchronized Path dockerInstaller(String id, String owner) {
        Job job = require(id, owner);
        Path path = job.directory.resolve(Component.DOCKER.file);
        if (!"IMPORT".equals(job.operation) || !job.parts.containsKey(Component.DOCKER) || !Files.isRegularFile(path)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "环境包没有可下载的宿主机安装脚本");
        }
        return path;
    }

    /** 丢弃尚待确认的导入任务并清理临时文件。
     * @param id 导入任务 ID
     * @param owner 当前账号
     */
    public synchronized void discard(String id, String owner) {
        Job job = require(id, owner);
        if (!"READY".equals(job.state)) throw new IllegalArgumentException("只能取消尚未执行的导入");
        jobs.remove(id);
        purge(job);
    }

    /** 关闭后台执行器并清理本服务持有的暂存目录。 */
    @PreDestroy
    public synchronized void close() {
        executor.shutdownNow();
        for (Job job : jobs.values()) purge(job);
    }

    private void pack(Job job) throws IOException {
        List<Map<String, Object>> manifestParts = new ArrayList<>();
        long remaining = MAX_BYTES - 65536;
        for (Part part : job.parts.values()) {
            progress(job, part, "RUNNING");
            Path target = job.directory.resolve(part.component.file);
            switch (part.component) {
                case DOCKER:
                    try (InputStream input = DOCKER_SCRIPT.getInputStream(); OutputStream output = Files.newOutputStream(target)) {
                        ProjectResourceStorage.copy(input, output, 131072);
                    }
                    break;
                case JAVA:
                case PYTHON:
                    String platform = images.transferBundleImage(false, part.component == Component.JAVA, part.image, target);
                    synchronized (this) { part.platform = platform; }
                    break;
                case ROOTS:
                    ProjectConsoleSettings roots = console.validateRoots(console.roots());
                    mapper.writeValue(target.toFile(), rootsMap(roots));
                    break;
                case PLATFORM:
                    Path running = build.runningJar();
                    if (running == null) throw new IllegalArgumentException("当前以源码运行，没有可导出的平台 JAR");
                    Files.copy(running, target);
                    PlatformUpdateApplicationService.validateJar(target);
                    Map<String, Object> version = build.read(target);
                    Object runningTime = build.current().get("builtAt");
                    if (runningTime != null && (version.get("builtAt") == null
                            || !Instant.parse(runningTime.toString()).equals(Instant.parse(version.get("builtAt").toString())))) {
                        throw new IllegalStateException("磁盘上的平台 JAR 已替换，请等待平台重启后再导出");
                    }
                    break;
                default: throw new IllegalStateException();
            }
            remaining -= Files.size(target);
            if (remaining < 0) throw new IllegalArgumentException("所选组件超过 4 GB，请分批导出");
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", part.component.id);
            entry.put("sha256", ProjectResourceStorage.hash(target));
            if (part.image != null) entry.put("image", part.image);
            if (part.platform != null) entry.put("platform", part.platform);
            manifestParts.add(entry);
            progress(job, part, "SUCCESS");
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", FORMAT);
        manifest.put("version", 1);
        manifest.put("createdAt", Instant.now().toString());
        manifest.put("components", manifestParts);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(job.archive()))) {
            zip.putNextEntry(new ZipEntry(MANIFEST));
            zip.write(mapper.writeValueAsBytes(manifest));
            zip.closeEntry();
            zip.setLevel(java.util.zip.Deflater.BEST_SPEED);
            for (Part part : job.parts.values()) {
                zip.putNextEntry(new ZipEntry(part.component.file));
                Files.copy(job.directory.resolve(part.component.file), zip);
                zip.closeEntry();
                Files.delete(job.directory.resolve(part.component.file));
            }
        }
        if (Files.size(job.archive()) > MAX_BYTES) throw new IllegalArgumentException("ZIP 超过 4 GB，请分批导出");
        setState(job, "SUCCESS", "环境 ZIP 已生成");
    }

    private void unpack(Job job, boolean admin, Component scope) throws IOException {
        Map<Component, Part> approved = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(job.archive().toFile())) {
            Map<String, ZipEntry> entries = new LinkedHashMap<>();
            Enumeration<? extends ZipEntry> list = zip.entries();
            while (list.hasMoreElements()) {
                ZipEntry entry = list.nextElement();
                if (entry.isDirectory() || entries.putIfAbsent(entry.getName(), entry) != null
                        || entries.size() > Component.values().length + 1) throw new IllegalArgumentException("环境 ZIP 含重复或未知条目");
            }
            JsonNode manifest = readJson(zip, entries.remove(MANIFEST), 65536);
            JsonNode components = manifest.path("components");
            if (!FORMAT.equals(manifest.path("format").asText()) || manifest.path("version").asInt() != 1
                    || !components.isArray() || components.size() == 0 || components.size() != entries.size()) {
                throw new IllegalArgumentException("请选择通过环境准备导出的标准 ZIP");
            }
            Map<Component, JsonNode> declarations = new LinkedHashMap<>();
            for (JsonNode component : components) {
                Component type = Component.byId(component.path("id").asText());
                if (!entries.containsKey(type.file)) throw new IllegalArgumentException("环境组件缺失：" + type.id);
                if (declarations.putIfAbsent(type, component) != null) throw new IllegalArgumentException("环境 ZIP 清单含重复组件");
            }
            if (scope != null && !declarations.containsKey(scope)) {
                throw new IllegalArgumentException("环境 ZIP 中缺少所选组件：" + scope.id);
            }
            long remaining = MAX_BYTES;
            for (Component type : Component.values()) {
                JsonNode declaration = declarations.get(type);
                if (declaration == null || (scope != null && scope != type)) continue;
                requirePermission(type, admin);
                ZipEntry item = entries.get(type.file);
                Path target = job.directory.resolve(type.file);
                Part part = new Part(type);
                if (type.image) {
                    part.image = imageReference(declaration.path("image").asText());
                    if (declaration.has("platform")) {
                        part.platform = declaration.path("platform").asText();
                        if (!part.platform.matches("linux/(amd64|arm64)")) throw new IllegalArgumentException("镜像组件平台无效：" + type.id);
                    }
                }
                if (item == null || item.getSize() <= 0 || item.getSize() > remaining
                        || (type == Component.ROOTS && item.getSize() > 65536)
                        || (type == Component.DOCKER && item.getSize() > 131072)) throw new IllegalArgumentException("环境组件缺失或大小无效：" + type.id);
                try (InputStream input = zip.getInputStream(item); OutputStream output = Files.newOutputStream(target)) {
                    remaining -= ProjectResourceStorage.copy(input, output, Math.min(remaining, item.getSize()));
                }
                if (!ProjectResourceStorage.hash(target).equals(declaration.path("sha256").asText())) {
                    throw new IllegalArgumentException("组件 SHA-256 校验失败：" + type.id);
                }
                if (type == Component.ROOTS) {
                    JsonNode roots = mapper.readTree(target.toFile());
                    if (roots == null || !roots.path("javaRoot").isTextual() || !roots.path("pythonRoot").isTextual()) {
                        throw new IllegalArgumentException("工作目录组件无效");
                    }
                    part.detail = new LinkedHashMap<>();
                    part.detail.put("javaRoot", roots.path("javaRoot").asText());
                    part.detail.put("pythonRoot", roots.path("pythonRoot").asText());
                }
                if (type == Component.PLATFORM) {
                    PlatformUpdateApplicationService.validateJar(target);
                    part.detail = build.read(target);
                }
                approved.put(type, part);
            }
        }
        Files.delete(job.archive());
        synchronized (this) {
            job.parts.putAll(approved);
            setState(job, "READY", "校验通过，确认目标环境后可导入");
        }
    }

    private void install(Job job, ProjectConsoleSettings roots) throws IOException {
        update.beginEnvironmentImport();
        try {
            validateImagePlatforms(job);
            for (Part part : job.parts.values()) {
                progress(job, part, "RUNNING");
                Path path = job.directory.resolve(part.component.file);
                switch (part.component) {
                    case DOCKER: break;
                    case JAVA:
                    case PYTHON:
                        images.transferBundleImage(true, part.component == Component.JAVA, part.image, path);
                        break;
                    case ROOTS:
                        console.roots(roots);
                        break;
                    case PLATFORM:
                        PlatformUpdateSettings settings = updateSettings.getSettings();
                        String taskId = update.upload(new StagedJar(path, settings.getArtifactName())).getTaskId();
                        synchronized (this) { job.platformTaskId = taskId; }
                        break;
                    default: throw new IllegalStateException();
                }
                progress(job, part, "SUCCESS");
            }
            if (job.parts.containsKey(Component.DOCKER)) {
                for (Part part : job.parts.values()) {
                    if (part.component != Component.DOCKER) deleteQuietly(job.directory.resolve(part.component.file));
                }
            } else purge(job);
            setState(job, "SUCCESS", job.platformTaskId == null ? "环境组件已导入" : "环境组件已导入，平台更新已进入自更新队列");
        } finally {
            update.endEnvironmentImport();
        }
    }

    private void validateImagePlatforms(Job job) {
        String expected = null;
        for (Part part : job.parts.values()) {
            if (part.platform == null) continue;
            if (expected == null) expected = images.nativePlatform();
            if (!part.platform.equals(expected)) {
                throw new IllegalArgumentException("环境包镜像 " + part.image + " 为 " + part.platform
                        + "，目标 Docker 需要 " + expected + "，请导出同架构的环境 ZIP");
            }
        }
    }

    private void deleteQuietly(Path path) {
        try { Files.deleteIfExists(path); }
        catch (IOException error) { org.slf4j.LoggerFactory.getLogger(EnvironmentBundleService.class).warn("无法清理环境包组件", error); }
    }

    private JsonNode readJson(ZipFile zip, ZipEntry entry, long limit) throws IOException {
        if (entry == null || entry.getSize() <= 0 || entry.getSize() > limit) throw new IllegalArgumentException("环境 ZIP 缺少有效清单");
        try (InputStream input = zip.getInputStream(entry); java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream()) {
            ProjectResourceStorage.copy(input, bytes, limit);
            JsonNode json = mapper.readTree(bytes.toByteArray());
            if (json == null) throw new IllegalArgumentException("环境 ZIP 清单为空");
            return json;
        }
    }

    private Map<String, Object> rootsMap(ProjectConsoleSettings roots) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("javaRoot", roots.getJavaRoot());
        result.put("pythonRoot", roots.getPythonRoot());
        return result;
    }

    private String imageReference(String value) {
        if (value == null || !value.trim().matches("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,250}")) throw new IllegalArgumentException("请选择有效的基础镜像");
        return value.trim();
    }

    private void requirePermission(Component component, boolean admin) {
        if (component == Component.PLATFORM && !admin) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅 admin 可交换平台 JAR");
    }

    private Job require(String id, String owner) {
        prune();
        Job job = jobs.get(id);
        if (job == null || !job.owner.equals(owner)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "环境包任务不存在或已过期");
        return job;
    }

    private Job reserve(String owner, String operation, String state) throws IOException {
        prune();
        requireIdle();
        if (jobs.size() >= MAX_JOBS) {
            String oldest = jobs.keySet().iterator().next();
            purge(jobs.remove(oldest));
        }
        Job job = new Job(owner, operation, state, storage.staging());
        jobs.put(job.id, job);
        return job;
    }

    private void requireIdle() {
        if (jobs.values().stream().anyMatch(Job::active)) throw new IllegalArgumentException("已有环境包任务正在执行");
    }

    private void prune() {
        Instant cutoff = Instant.now().minusSeconds(3600);
        jobs.values().removeIf(job -> {
            if (job.active() || !job.updatedAt.isBefore(cutoff)) return false;
            purge(job);
            return true;
        });
    }

    private void purge(Job job) {
        try { FileSystemUtils.deleteRecursively(job.directory); }
        catch (IOException error) { org.slf4j.LoggerFactory.getLogger(EnvironmentBundleService.class).warn("无法清理环境包暂存目录", error); }
    }

    private void run(Job job, Work work) {
        try { work.run(); }
        catch (IOException | RuntimeException error) {
            purge(job);
            synchronized (this) {
                for (Part part : job.parts.values()) if ("RUNNING".equals(part.state)) part.state = "FAILED";
                setState(job, "FAILED", error instanceof ResponseStatusException ? ((ResponseStatusException) error).getReason()
                        : Objects.toString(error.getMessage(), "处理环境包失败"));
            }
        }
    }

    private synchronized void progress(Job job, Part part, String state) {
        part.state = state;
        job.updatedAt = Instant.now();
    }

    private synchronized void setState(Job job, String state, String message) {
        job.state = state;
        job.message = message;
        job.updatedAt = Instant.now();
    }

    private Map<String, Object> snapshot(Job job) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", job.id);
        result.put("operation", job.operation);
        result.put("state", job.state);
        result.put("message", job.message);
        result.put("platformTaskId", job.platformTaskId);
        result.put("importComponent", job.importScope == null ? null : job.importScope.id);
        List<Map<String, Object>> components = new ArrayList<>();
        for (Part part : job.parts.values()) {
            Map<String, Object> component = new LinkedHashMap<>();
            component.put("id", part.component.id);
            component.put("image", part.image);
            component.put("platform", part.platform);
            component.put("state", part.state);
            component.put("detail", part.detail);
            components.add(component);
        }
        result.put("components", components);
        return result;
    }

    private enum Component {
        DOCKER("docker-installer", "shipyard-docker.sh", false), JAVA("java-image", "java-image.tar", true), PYTHON("python-image", "python-image.tar", true),
        ROOTS("work-directories", "work-directories.json", false), PLATFORM("platform-jar", "platform.jar", false);
        final String id;
        final String file;
        final boolean image;
        Component(String id, String file, boolean image) { this.id = id; this.file = file; this.image = image; }
        static Component byId(String id) {
            return Arrays.stream(values()).filter(component -> component.id.equals(id)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("环境 ZIP 含未知组件"));
        }
    }

    private static class Part {
        final Component component;
        String image;
        String platform;
        String state = "PENDING";
        Map<String, Object> detail;
        Part(Component component) { this.component = component; }
    }

    private static class Job {
        final String id = UUID.randomUUID().toString();
        final String owner;
        final String operation;
        final Path directory;
        final Map<Component, Part> parts = new LinkedHashMap<>();
        Instant updatedAt = Instant.now();
        String state;
        String message;
        String platformTaskId;
        Component importScope;
        Job(String owner, String operation, String state, Path directory) {
            this.owner = owner; this.operation = operation; this.state = state; this.directory = directory;
            this.message = "PACKING".equals(state) ? "正在生成环境 ZIP" : "正在校验环境 ZIP";
        }
        Path archive() { return directory.resolve("environment.zip"); }
        boolean active() { return "PACKING".equals(state) || "VALIDATING".equals(state) || "APPLYING".equals(state); }
    }

    private interface Work { void run() throws IOException; }

    private static class StagedJar implements MultipartFile {
        private final Path path;
        private final String name;
        StagedJar(Path path, String name) { this.path = path; this.name = name; }
        @Override public String getName() { return "file"; }
        @Override public String getOriginalFilename() { return name; }
        @Override public String getContentType() { return "application/java-archive"; }
        @Override public boolean isEmpty() { return getSize() <= 0; }
        @Override public long getSize() { return path.toFile().length(); }
        @Override public byte[] getBytes() throws IOException { return Files.readAllBytes(path); }
        @Override public InputStream getInputStream() throws IOException { return Files.newInputStream(path); }
        @Override public void transferTo(File destination) throws IOException { Files.copy(path, destination.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    }
}
