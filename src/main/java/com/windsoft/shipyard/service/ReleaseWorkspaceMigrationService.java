package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.ProjectProfile;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.Parameter;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.entity.DeployConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * @author xiesong
 * @date 2026-12-03
 * @description 发布工作目录迁移、运行服务恢复及迁移后源目录手动清理
 */
@Service
public class ReleaseWorkspaceMigrationService {
    private final ProjectConsoleService console;
    private final DeployConfigService configs;
    private final ProjectRuntimeService runtime;
    private final DeployHistoryService history;
    private final DeploymentAdmissionService admission;
    private final PythonDependencyRepository repository;
    private final CenterCapabilities center;
    private final ObjectMapper mapper;
    private final Path platformRoot, records;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment;
    private volatile ObjectNode active;

    /**
     * 构建迁移服务。
     * @param console 工作目录与参数服务
     * @param configs 部署配置服务
     * @param runtime 运行管理服务
     * @param history 当前制品启动服务
     * @param admission 发布准入服务
     * @param repository 依赖仓库服务
     * @param center 中心能力设置
     * @param mapper JSON 序列化器
     * @param root 平台资源目录
     */
    public ReleaseWorkspaceMigrationService(ProjectConsoleService console, DeployConfigService configs,
            ProjectRuntimeService runtime, DeployHistoryService history, DeploymentAdmissionService admission,
            PythonDependencyRepository repository, CenterCapabilities center, ObjectMapper mapper,
            @Value("${app.resource-root:${user.dir}}") String root) {
        this.console = console; this.configs = configs; this.runtime = runtime; this.history = history;
        this.admission = admission; this.repository = repository; this.center = center; this.mapper = mapper;
        platformRoot = Paths.get(root).toAbsolutePath().normalize();
        records = platformRoot.resolve("db/workspace-migrations");
    }

    /** 查询最近任务和待清理的成功记录。 @return 任务列表 @throws IOException 记录读取失败 */
    public synchronized JsonNode status() throws IOException {
        com.fasterxml.jackson.databind.node.ArrayNode jobs = mapper.createArrayNode();
        if (Files.isDirectory(records)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(records, "*.json")) {
                for (Path file : files) {
                    ObjectNode job = (ObjectNode) mapper.readTree(file.toFile());
                    if ("RUNNING".equals(job.path("state").asText()) && active == null) {
                        job.put("state", "FAILED").put("message", "迁移执行期间平台退出，请核对源和目标及项目状态");
                    }
                    jobs.add(job);
                }
            }
        }
        return jobs;
    }

    /**
     * 受理一个发布目录的迁移，后台执行完整的停止、复制及恢复启动。
     * @param kind JAVA 或 PYTHON
     * @param destination 目标目录
     * @return 迁移任务
     * @throws IOException 无法读取目录或保存任务
     */
    public synchronized JsonNode start(String kind, String destination) throws IOException {
        requireLinux();
        if (active != null) throw new IllegalArgumentException("已有迁移任务正在执行");
        ProjectConsoleSettings before = console.workspaceSnapshot();
        if (!Arrays.asList("JAVA", "PYTHON").contains(kind)) throw new IllegalArgumentException("请选择 Java 或 Python 工作目录");
        Path source = existingRoot("JAVA".equals(kind) ? before.getJavaRoot() : before.getPythonRoot());
        Path other = existingRoot("JAVA".equals(kind) ? before.getPythonRoot() : before.getJavaRoot());
        Path target = newRoot(destination);
        checkProtected(source); checkProtected(target);
        if (overlaps(source, target) || overlaps(other, target) || overlaps(source, other)) throw new IllegalArgumentException("发布目录及迁移目标不能重叠");
        checkMounts(source);
        for (String child : Arrays.asList("sources", "run", "logs", "scripts")) {
            if (!Files.isDirectory(source.resolve(child), LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("源目录缺少平台工作子目录：" + child);
        }
        admission.requireUpdateAllowed();
        ObjectNode job = mapper.createObjectNode().put("id", UUID.randomUUID().toString()).put("runtime", kind)
                .put("source", source.toString()).put("target", target.toString()).put("state", "RUNNING")
                .put("createdAt", System.currentTimeMillis()).put("message", "正在核对受影响的服务")
                .put("sourceIdentity", identity(source));
        Thread worker = new Thread(() -> execute(job, source, target, before), "release-workspace-migration");
        worker.setDaemon(true);
        admission.reserveWorkspaceMigration(worker);
        try {
            persist(job);
            active = job.deepCopy();
            worker.start();
        } catch (IOException | RuntimeException error) {
            admission.cancelWorkspaceMigration(worker);
            active = null;
            throw error;
        }
        return job.deepCopy();
    }

    private void execute(ObjectNode job, Path source, Path target, ProjectConsoleSettings before) {
        Map<Long, DeployConfig> originals = new LinkedHashMap<>(), replacements = new LinkedHashMap<>();
        Map<Long, Long> running = new LinkedHashMap<>();
        Set<Long> stopped = new LinkedHashSet<>(), attempted = new LinkedHashSet<>();
        boolean switched = false;
        try {
            if (!admission.isWorkspaceMigrationOwner()) throw new IllegalStateException("迁移准入未保留");
            ProjectConsoleSettings next = mapper.convertValue(before, ProjectConsoleSettings.class);
            if ("JAVA".equals(job.path("runtime").asText())) next.setJavaRoot(target.toString()); else next.setPythonRoot(target.toString());
            plan(job.path("runtime").asText(), source, target, before, next, originals, replacements, running);
            job.put("affectedProjects", originals.size()).put("runningProjects", running.size());
            phase(job, "正在停止原来运行的服务");
            for (Long id : running.keySet()) {
                stopped.add(id);
                stopAndAwait(id);
            }
            checkRunningReferences(source);
            checkContainerMounts(source, true);
            phase(job, "正在复制完整发布目录");
            if (!identity(source).equals(job.path("sourceIdentity").asText())) throw new IOException("源目录已发生变化");
            Files.createDirectory(target);
            run("cp", "-a", "--", source.toString() + "/.", target.toString());
            rebaseLinks(target, source);
            phase(job, "正在切换发布目录和项目路径");
            switched = true;
            apply(next, replacements);
            for (Map.Entry<Long, Long> entry : running.entrySet()) {
                attempted.add(entry.getKey());
                phase(job, "正在恢复服务 " + originals.get(entry.getKey()).getName());
                launch(entry.getKey(), entry.getValue());
            }
            checkRunningReferences(source);
            checkContainerMounts(source, true);
            job.put("state", "SUCCESS").put("message", "迁移完成，原目录保留，可手动确认清理")
                    .put("targetIdentity", identity(target));
        } catch (Exception failure) {
            boolean recovered = true;
            try {
                if (switched) {
                    for (Long id : attempted) {
                        ProjectRuntimeStatus current = runtime.status(id);
                        if ("RUNNING".equals(current.getState())) stopAndAwait(id);
                        if (!Arrays.asList("RUNNING", "STOPPED").contains(current.getState())) throw new IOException("目标实例状态无法确认");
                    }
                    apply(before, originals);
                }
                for (Long id : stopped) if (!"RUNNING".equals(runtime.status(id).getState())) launch(id, running.get(id));
            } catch (Exception rollback) { recovered = false; }
            job.put("state", "FAILED").put("message", (recovered ? "迁移失败，已恢复原配置及运行服务：" : "迁移失败，自动恢复未完成，请检查项目：") + failure.getMessage());
        } finally {
            try { persist(job); } catch (IOException error) { org.slf4j.LoggerFactory.getLogger(getClass()).error("迁移记录写入失败", error); }
            admission.releaseWorkspaceMigration();
            active = null;
        }
    }

    private void plan(String kind, Path source, Path target, ProjectConsoleSettings before, ProjectConsoleSettings next,
            Map<Long, DeployConfig> originals, Map<Long, DeployConfig> replacements, Map<Long, Long> running) {
        String from = source.toString(), to = target.toString();
        for (DeployConfig config : configs.getAllConfigs()) {
            ProjectProfile profile = before.getProjects().get(config.getId().toString());
            boolean selected = profile != null && kind.equals(profile.getRuntime()) && !profile.getScript().isEmpty();
            DeployConfig replacement = mapper.convertValue(config, DeployConfig.class);
            replacement.setDeployPath(rebase(config.getDeployPath(), from, to));
            replacement.setWorkingDirectory(rebase(config.getWorkingDirectory(), from, to));
            replacement.setCommand(rebase(config.getCommand(), from, to));
            boolean changed = !Objects.equals(replacement.getDeployPath(), config.getDeployPath())
                    || !Objects.equals(replacement.getWorkingDirectory(), config.getWorkingDirectory()) || !Objects.equals(replacement.getCommand(), config.getCommand());
            ProjectProfile updated = next.getProjects().get(config.getId().toString());
            if (updated != null) {
                for (Parameter parameter : updated.getParameters()) {
                    String value = parameter.getValue(), fallback = parameter.getDefaultValue();
                    parameter.setValue(rebaseParameter(value, from, to));
                    parameter.setDefaultValue(rebaseParameter(fallback, from, to));
                    changed |= !Objects.equals(value, parameter.getValue()) || !Objects.equals(fallback, parameter.getDefaultValue());
                }
            }
            if (!selected && !changed) continue;
            if (PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())) throw new IllegalArgumentException("工作目录包含平台自身配置，请先迁移平台");
            if (DeployConfig.DeployType.FRONTEND == DeployConfig.DeployType.fromCode(config.getDeployType())) {
                originals.put(config.getId(), config); replacements.put(config.getId(), replacement);
                continue;
            }
            ProjectRuntimeStatus current = runtime.status(config.getId());
            if ("RUNNING".equals(current.getState())) {
                if (!current.isCanStop() || current.getArtifactFileId() == null || !current.isArtifactAvailable() || !selected
                        || !Arrays.asList("shipyard-java-start.sh", "shipyard-python-start.sh").contains(profile.getScript())) {
                    throw new IllegalArgumentException("服务无法通过当前制品安全恢复：" + config.getName());
                }
                running.put(config.getId(), current.getArtifactFileId());
            } else if (!Arrays.asList("STOPPED", "UNBOUND").contains(current.getState())) {
                throw new IllegalArgumentException("服务运行状态无法确认：" + config.getName());
            }
            originals.put(config.getId(), config); replacements.put(config.getId(), replacement);
        }
        if (repository.configured()) {
            Map<String, String> environment = new HashMap<>(); repository.applyEnvironment(environment);
            for (String value : environment.values()) if (value != null && (value.equals(from) || value.startsWith(from + "/")))
                throw new IllegalArgumentException("依赖仓库位于发布目录中，请先通过依赖仓库功能迁移");
        }
    }

    private String rebaseParameter(String value, String from, String to) {
        return value == null ? null : ProjectWorkspaceMigration.command(ProjectWorkspaceMigration.parameter(value, from, to, mapper), from, to);
    }
    private static String rebase(String value, String from, String to) {
        if (value == null) return null;
        return ProjectWorkspaceMigration.command(ProjectWorkspaceMigration.path(value, from, to), from, to);
    }
    private void apply(ProjectConsoleSettings settings, Map<Long, DeployConfig> changes) {
        console.applyWorkspaceSnapshot(settings, changes.values());
    }
    private void stopAndAwait(Long id) throws IOException, InterruptedException {
        ProjectRuntimeStatus state = runtime.stop(id);
        for (int attempt = 0; attempt < 150; attempt++) {
            if ("STOPPED".equals(state.getState())) return;
            Thread.sleep(200);
            state = runtime.status(id);
        }
        throw new IOException("服务未完全停止：" + id);
    }

    private void launch(Long id, Long artifact) throws IOException {
        history.launchCurrentArtifact(artifact, id, (percent, message) -> {}, line -> {});
        ProjectRuntimeStatus current = runtime.status(id);
        if (!"RUNNING".equals(current.getState())) throw new IOException("服务启动后运行状态异常：" + id);
    }

    /**
     * 清理已成功迁移的特定源目录，必须确认完整源路径。
     * @param id 成功任务标识
     * @param confirmedSource 用户确认的源目录
     * @return 清理结果
     * @throws IOException 目录验证或清理失败
     */
    public synchronized JsonNode cleanup(String id, String confirmedSource) throws IOException {
        requireLinux();
        if (active != null) throw new IllegalArgumentException("迁移任务尚未结束");
        if (id == null || !id.matches("[0-9a-f-]{36}")) throw new IllegalArgumentException("迁移任务标识无效");
        Path file = records.resolve(id + ".json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("迁移任务不存在");
        ObjectNode job = (ObjectNode) mapper.readTree(file.toFile());
        if (!"SUCCESS".equals(job.path("state").asText()) || job.path("cleaned").asBoolean() || !Objects.equals(confirmedSource, job.path("source").asText())) throw new IllegalArgumentException("请确认尚未清理的成功迁移记录");
        Path source = existingRoot(confirmedSource), target = existingRoot(job.path("target").asText());
        checkProtected(source);
        if (!identity(source).equals(job.path("sourceIdentity").asText()) || !identity(target).equals(job.path("targetIdentity").asText())) throw new IllegalArgumentException("源或目标目录已变化，禁止清理");
        admission.reserveWorkspaceMigration();
        try {
            ProjectConsoleSettings roots = console.workspaceSnapshot();
            if (overlaps(source, existingRoot(roots.getJavaRoot())) || overlaps(source, existingRoot(roots.getPythonRoot()))) throw new IllegalArgumentException("源目录仍是发布工作目录");
            if (!target.toString().equals("JAVA".equals(job.path("runtime").asText()) ? roots.getJavaRoot() : roots.getPythonRoot())) throw new IllegalArgumentException("目标目录已不是当前发布目录");
            for (DeployConfig config : configs.getAllConfigs()) {
                if (uses(config.getDeployPath(), source) || uses(config.getWorkingDirectory(), source) || uses(config.getCommand(), source)) throw new IllegalArgumentException("项目仍引用源目录：" + config.getName());
            }
            for (ProjectProfile profile : roots.getProjects().values()) for (Parameter parameter : profile.getParameters()) {
                if (uses(parameter.getValue(), source) || uses(parameter.getDefaultValue(), source)) throw new IllegalArgumentException("项目参数仍引用源目录");
            }
            checkMounts(source);
            checkRunningReferences(source);
            checkContainerMounts(source, false);
            Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException { Files.delete(file); return FileVisitResult.CONTINUE; }
                @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException { if (error != null) throw error; Files.delete(dir); return FileVisitResult.CONTINUE; }
            });
            job.put("cleaned", true).put("message", "源目录已手动清理"); persist(job); return job;
        } finally { admission.releaseWorkspaceMigration(); }
    }

    private static boolean uses(String value, Path source) { return value != null && value.contains(source.toString()); }
    private void requireLinux() {
        if (!center.hasFullAccess() || !Files.isDirectory(Paths.get("/proc/self"))) throw new IllegalArgumentException("需要已解锁的 Linux 发布中心");
    }
    private void checkProtected(Path path) throws IOException {
        if (path.getNameCount() < 2 || Arrays.asList("etc", "proc", "sys", "dev", "boot", "usr", "bin", "sbin", "lib", "lib64", "root").contains(path.getName(0).toString()) || overlaps(path, platformRoot.toRealPath())) throw new IllegalArgumentException("目录与平台安装目录重叠");
        String upload = environment.getProperty("app.upload-dir", platformRoot.resolve("uploads").toString());
        String database = environment.getProperty("spring.datasource.url", "jdbc:sqlite:" + platformRoot.resolve("db/deploy.db"));
        if (protectedPath(path, upload) || (database.startsWith("jdbc:sqlite:") && protectedPath(path, database.substring("jdbc:sqlite:".length())))) {
            throw new IllegalArgumentException("目录包含平台数据库或制品上传目录");
        }
        Optional<DeployConfig> platform = configs.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE);
        if (platform.isPresent() && (uses(platform.get().getDeployPath(), path) || uses(platform.get().getWorkingDirectory(), path) || uses(platform.get().getCommand(), path))) {
            throw new IllegalArgumentException("平台自身更新配置仍引用此目录，请先迁移平台");
        }
        if (repository.configured()) {
            Map<String, String> env = new HashMap<>(); repository.applyEnvironment(env);
            for (String value : env.values()) if (value != null && value.startsWith("/") && overlaps(path, Paths.get(value).normalize())) throw new IllegalArgumentException("目录与依赖仓库重叠");
        }
    }
    private boolean protectedPath(Path path, String value) throws IOException {
        if (value == null || value.isEmpty()) return false;
        Path location = Paths.get(value).toAbsolutePath().normalize();
        if (Files.exists(location)) location = location.toRealPath();
        return overlaps(path, location);
    }
    private static boolean overlaps(Path a, Path b) { return a.startsWith(b) || b.startsWith(a); }
    private static Path existingRoot(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) throw new IllegalArgumentException("请先设置发布工作目录");
        Path path = Paths.get(raw).normalize();
        if (!path.isAbsolute() || path.getParent() == null || !path.equals(path.toRealPath()) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("需要真实的绝对目录：" + path);
        return path;
    }
    private static Path newRoot(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) throw new IllegalArgumentException("请输入目标目录");
        Path path = Paths.get(raw).normalize();
        if (!path.isAbsolute() || path.getParent() == null || !path.getParent().equals(path.getParent().toRealPath()) || Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("目标须为上级目录已存在且尚未创建的绝对路径");
        return path;
    }
    private static String identity(Path path) throws IOException {
        Object key = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
        if (key == null) throw new IOException("无法验证目录身份");
        return key.toString();
    }
    private static void checkMounts(Path source) throws IOException {
        for (String line : Files.readAllLines(Paths.get("/proc/self/mountinfo"), StandardCharsets.UTF_8)) {
            String[] fields = line.split(" ");
            if (fields.length > 4 && Paths.get(fields[4].replace("\\040", " ").replace("\\011", "\t").replace("\\134", "\\")).startsWith(source)) throw new IOException("源目录包含挂载点，请先解除挂载：" + fields[4]);
        }
    }
    private static boolean linkReferences(Path link, Path source) throws IOException {
        try {
            Path destination = Files.readSymbolicLink(link);
            return destination.isAbsolute() && destination.startsWith(source);
        } catch (NoSuchFileException | AccessDeniedException ex) { return false; }
    }

    private static void checkRunningReferences(Path source) throws IOException {
        try (DirectoryStream<Path> processes = Files.newDirectoryStream(Paths.get("/proc"), "[0-9]*")) {
            for (Path process : processes) {
                if (linkReferences(process.resolve("cwd"), source) || linkReferences(process.resolve("exe"), source)) {
                    throw new IOException("仍有进程使用源目录：" + process.getFileName());
                }
                try {
                    String command = new String(Files.readAllBytes(process.resolve("cmdline")), StandardCharsets.UTF_8);
                    for (String argument : command.split("\u0000")) {
                        if (argument.equals(source.toString()) || argument.startsWith(source + "/")) throw new IOException("仍有进程引用源目录：" + process.getFileName());
                    }
                } catch (NoSuchFileException | AccessDeniedException ignored) { }
                try (DirectoryStream<Path> descriptors = Files.newDirectoryStream(process.resolve("fd"))) {
                    for (Path fd : descriptors) if (linkReferences(fd, source)) throw new IOException("仍有文件被进程打开：" + process.getFileName());
                } catch (NoSuchFileException | AccessDeniedException ignored) { }
            }
        }
    }

    private void checkContainerMounts(Path source, boolean runningOnly) throws IOException {
        // Docker is optional for Java-only Linux installations. If installed, inspection must succeed.
        String ids;
        try { ids = run("docker", "ps", runningOnly ? "-q" : "-aq").trim(); }
        catch (IOException ex) {
            if (ex.getCause() instanceof IOException && ex.getCause().getMessage().contains("error=2")) return;
            throw ex;
        }
        for (String id : ids.split("\\s+")) {
            if (id.isEmpty()) continue;
            JsonNode mounts = mapper.readTree(run("docker", "inspect", "--format", "{{json .Mounts}}", id));
            for (JsonNode mount : mounts) if ("bind".equals(mount.path("Type").asText()) && overlaps(Paths.get(mount.path("Source").asText()), source)) throw new IOException("容器仍挂载源目录，请先迁移或清理该容器：" + id);
        }
    }
    private static String run(String... args) throws IOException {
        Path output = Files.createTempFile("shipyard-workspace-command-", ".log");
        try {
            Process process;
            try { process = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(output.toFile()).start(); }
            catch (IOException ex) { throw new IOException("无法执行 " + args[0], ex); }
            if (!process.waitFor("cp".equals(args[0]) ? 86400 : 60, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IOException("执行超时：" + args[0]); }
            if (process.exitValue() != 0) throw new IOException("执行失败：" + args[0] + "，退出码 " + process.exitValue());
            return new String(Files.readAllBytes(output), StandardCharsets.UTF_8);
        } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IOException("迁移命令被中断", ex); }
        finally { Files.deleteIfExists(output); }
    }
    private static void rebaseLinks(Path target, Path source) throws IOException {
        Files.walkFileTree(target, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink()) {
                    Path link = Files.readSymbolicLink(file);
                    if (link.isAbsolute() && link.startsWith(source)) {
                        Files.delete(file); Files.createSymbolicLink(file, target.resolve(source.relativize(link)));
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
    private void phase(ObjectNode job, String message) throws IOException { job.put("message", message); persist(job); }
    private void persist(ObjectNode job) throws IOException {
        Files.createDirectories(records);
        Path temporary = Files.createTempFile(records, "record-", ".tmp");
        try {
            mapper.writeValue(temporary.toFile(), job);
            Files.move(temporary, records.resolve(job.path("id").asText() + ".json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
    }
}
