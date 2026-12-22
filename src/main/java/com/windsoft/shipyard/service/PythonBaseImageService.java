package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description Python 初始化基础镜像检查及有界异步 Docker 离线导入导出
 */
@Service
public class PythonBaseImageService {
    public static final String DEFAULT_IMAGE = "pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110";
    public static final String DEFAULT_JAVA_IMAGE = "eclipse-temurin:8-jre";
    private static final Pattern IMAGE_REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,250}");
    private static final long MAX_UPLOAD_BYTES = 4L * 1024 * 1024 * 1024;
    private static final int MAX_JOBS = 5;
    private static final long RETENTION_SECONDS = 24 * 60 * 60;
    private final RuntimeCommandRunner runner;
    private final ProjectResourceStorage storage;
    private final ObjectMapper mapper;
    private ReentrantLock transfer = new ReentrantLock();
    private ImageArtifactStore artifacts;

    @org.springframework.beans.factory.annotation.Autowired
    void connectArtifacts(ImageArtifactStore store) {
        artifacts = store;
        transfer = store.transfer;
    }
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "python-base-image");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 创建镜像初始化服务。
     * @param runner 有超时的参数化命令执行器
     * @param storage 平台隔离暂存目录
     * @param mapper Docker 元数据解析器
     */
    public PythonBaseImageService(RuntimeCommandRunner runner, ProjectResourceStorage storage, ObjectMapper mapper) {
        this.runner = runner;
        this.storage = storage;
        this.mapper = mapper;
    }

    /**
     * 查询平台进程可访问的 Docker Engine、Compose 版本及带 Python 运行时标签的镜像。
     * @return 平台进程和 Docker 的架构、组件版本及有标签的镜像引用
     */
    public Map<String, Object> environment() {
        String engine = dockerOutput("version", "--format", "{{.Server.Version}}");
        String compose = dockerOutput("compose", "version", "--short");
        TreeSet<String> images = new TreeSet<>();
        if (!engine.isEmpty()) {
            String listing = dockerOutput("image", "ls", "--filter", "label=io.pywork.runtime=2", "--filter",
                    "label=io.pywork.uv.version=0.13.7", "--format", "{{.Repository}}:{{.Tag}}");
            for (String line : listing.split("\\R")) {
                String reference = line.trim();
                if (IMAGE_REFERENCE.matcher(reference).matches()) images.add(reference);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("hostOs", System.getProperty("os.name", ""));
        result.put("hostArchitecture", DockerRuntimePlatform.architecture(System.getProperty("os.arch")));
        if (!engine.isEmpty()) {
            try {
                DockerRuntimePlatform platform = DockerRuntimePlatform.daemon(runner);
                result.put("dockerPlatform", platform.reference());
                result.put("pythonPlatformSupported", platform.supported());
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // Engine version and host architecture remain useful when the platform probe fails.
            }
        }
        result.put("engineVersion", engine);
        result.put("composeVersion", compose);
        result.put("images", new ArrayList<>(images));
        return result;
    }

    private String dockerOutput(String... args) {
        List<String> command = new ArrayList<>(args.length + 1);
        command.add("docker");
        Collections.addAll(command, args);
        try {
            RuntimeCommandRunner.Result result = runner.run(command, null, 10);
            return result.getExitCode() == 0 ? result.getOutput().trim() : "";
        } catch (IllegalStateException error) {
            return "";
        }
    }

    boolean dockerAvailable() { return !dockerOutput("version", "--format", "{{.Server.Version}}").isEmpty(); }

    String nativePlatform() {
        DockerRuntimePlatform target = DockerRuntimePlatform.daemon(runner);
        if (!target.supported()) throw new IllegalArgumentException("基础镜像需要 Linux ARM64 或 X86_64，当前 Docker 为 " + target.reference());
        return target.reference();
    }

    /**
     * 检查目标服务器的 Docker 和指定镜像，查询不会拉取或运行镜像。
     * @param selectedImage 镜像引用，留空使用内置默认镜像
     * @return Docker 可用性、镜像存在性、运行兼容性和恢复提示
     */
    public Map<String, Object> inspect(String selectedImage) {
        return inspectImage(image(selectedImage), false);
    }

    /** 检查 Java 基础镜像的系统、架构和 Java 环境声明。
     * @param selectedImage 镜像引用，留空使用默认 Java 8 JRE 镜像
     * @return Docker 和 Java 镜像的就绪状态
     */
    public Map<String, Object> inspectJava(String selectedImage) {
        return inspectImage(image(selectedImage == null || selectedImage.trim().isEmpty() ? DEFAULT_JAVA_IMAGE : selectedImage), true);
    }

    /** 检查所选 Python 版本对应的 ARM64 依赖产出镜像。
     * @param selectedImage 项目原生运行镜像引用
     * @return 独立 ARM64 标签的就绪状态
     * @throws IllegalArgumentException 镜像引用无法转换为 ARM64 标签
     */
    public Map<String, Object> inspectArmBuild(String selectedImage) {
        return inspectImage(DockerRuntimePlatform.armReference(image(selectedImage)), false, true);
    }

    private Map<String, Object> inspectImage(String image, boolean javaImage) {
        return inspectImage(image, javaImage, false);
    }

    private Map<String, Object> inspectImage(String image, boolean javaImage, boolean armBuild) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("image", image);
        result.put("dockerAvailable", false);
        result.put("present", false);
        result.put("ready", false);
        try {
            DockerRuntimePlatform host = DockerRuntimePlatform.daemon(runner);
            DockerRuntimePlatform target = armBuild ? DockerRuntimePlatform.parse("linux/arm64") : host;
            result.put("dockerAvailable", true);
            result.put("hostArchitecture", host.architecture);
            result.put("targetPlatform", target.reference());
            RuntimeCommandRunner.Result inspection = runner.run(Arrays.asList("docker", "image", "inspect", image), null, 15);
            if (inspection.getExitCode() != 0) {
                result.put("message", "服务器缺少此基础镜像，请先导入适用于 " + target.reference() + " 的离线镜像包。\n" + inspection.getOutput());
                return result;
            }
            JsonNode info = mapper.readTree(inspection.getOutput()).path(0);
            if (info.isMissingNode()) throw new IOException("镜像元数据为空");
            JsonNode labels = info.path("Config").path("Labels");
            boolean compatible = target.matches(info.path("Os").asText(), info.path("Architecture").asText());
            boolean runtime = javaImage
                    ? hasJavaEnvironment(info.path("Config").path("Env"))
                    : "2".equals(labels.path("io.pywork.runtime").asText()) && "0.13.7".equals(labels.path("io.pywork.uv.version").asText());
            boolean ready = compatible && host.supported() && runtime;
            result.put("present", true);
            result.put("ready", ready);
            result.put("architecture", info.path("Architecture").asText());
            result.put("id", info.path("Id").asText());
            List<String> tags = new ArrayList<>();
            info.path("RepoTags").forEach(tag -> tags.add(tag.asText()));
            result.put("repoTags", tags);
            result.put("os", info.path("Os").asText());
            result.put("size", info.path("Size").asLong());
            result.put("message", ready ? (armBuild ? "ARM64 依赖产出镜像已导入。" : javaImage ? "Java 基础镜像已就绪。" : "基础镜像已就绪，可用于 Python 发布。")
                    : !host.supported() ? "当前 Docker 为 " + host.reference() + "，此运行环境需要 Linux ARM64 或 X86_64。"
                    : !compatible ? "镜像系统或 CPU 架构与所选目标不一致，请导入适用于 " + target.reference() + " 的镜像。"
                    : javaImage ? "请使用声明 JAVA_HOME 或 JAVA_VERSION 的 Linux Java 镜像。"
                    : "镜像已存在，但内置脚本要求 Linux PYWORK runtime v2 和 UV 0.13.7，请核对镜像版本。");
        } catch (IOException | IllegalStateException | IllegalArgumentException error) {
            result.put("message", "无法检查基础镜像：" + error.getMessage());
        }
        return result;
    }

    private boolean hasJavaEnvironment(JsonNode environment) {
        for (JsonNode value : environment) {
            String entry = value.asText();
            if (entry.matches("JAVA_(HOME|VERSION)=.+")) return true;
        }
        return false;
    }

    /** 在标准 ZIP 的隔离目录中导出或导入单个基础镜像。
     * @param importing 是否执行 Docker load
     * @param javaImage 是否为 Java 镜像
     * @param reference 包中声明的镜像引用
     * @param archive Docker save 归档路径
     * @return 导出或导入后核验的 Docker 平台
     * @throws IOException 归档不可读取或 Docker 未生成归档
     * @throws IllegalArgumentException 镜像不可用或导入后的镜像与包不符
     */
    public String transferBundleImage(boolean importing, boolean javaImage, String reference, Path archive) throws IOException {
        String validated = image(reference);
        transfer.lock();
        try {
            if (!importing && artifacts != null) artifacts.ensurePresent(validated, nativePlatform());
            Map<String, Object> inspected = importing ? null : inspectImage(validated, javaImage);
            if (!importing) requireReady(inspected);
            List<String> command = importing
                    ? Arrays.asList("docker", "image", "load", "--input", archive.toString())
                    : Arrays.asList("docker", "image", "save", "--output", archive.toString(), validated);
            RuntimeCommandRunner.Result result = runner.run(command, archive.getParent(), 1800);
            if (result.getExitCode() != 0) throw new IllegalArgumentException("Docker 镜像传输失败：" + result.getOutput());
            if (importing) {
                inspected = inspectImage(validated, javaImage);
                requireReady(inspected);
                if (!loadedExpectedImage(result.getOutput(), inspected)) throw new IllegalArgumentException("归档未加载声明的镜像：" + validated);
                if (artifacts != null) artifacts.captureLoaded(result.getOutput());
            } else if (!Files.isRegularFile(archive) || Files.size(archive) == 0) {
                throw new IOException("Docker 未生成镜像归档");
            }
            return String.valueOf(inspected.get("targetPlatform"));
        } finally {
            transfer.unlock();
        }
    }

    private void requireReady(Map<String, Object> image) {
        if (!Boolean.TRUE.equals(image.get("ready"))) throw new IllegalArgumentException(String.valueOf(image.get("message")));
    }

    /**
     * 暂存上传的 Docker save 归档并后台导入，完成后校验目标镜像。
     * @param selectedImage 导入后必须存在的镜像引用
     * @param file tar 或 tar.gz 镜像归档，最大 4GB
     * @return 已接受的导入任务
     * @throws IOException 无法暂存上传文件
     * @throws IllegalArgumentException 文件无效或已有镜像任务
     */
    public synchronized Map<String, Object> startImport(String selectedImage, MultipartFile file) throws IOException {
        return submitImport(image(selectedImage), false, false, file);
    }

    /** 暂存 Java 基础镜像并在加载后检查运行环境。
     * @param selectedImage 预期镜像引用，留空使用默认 Java 镜像
     * @param file Docker save 生成的镜像归档
     * @return 后台导入任务快照
     * @throws IOException 无法暂存归档
     * @throws IllegalArgumentException 镜像引用或归档无效，或已有任务
     */
    public synchronized Map<String, Object> startJavaImport(String selectedImage, MultipartFile file) throws IOException {
        String reference = selectedImage == null || selectedImage.trim().isEmpty() ? DEFAULT_JAVA_IMAGE : selectedImage;
        return submitImport(image(reference), true, false, file);
    }

    /** 将 ARM64 Python 归档加载为与原运行镜像独立的标签。
     * @param selectedImage 项目原生运行镜像引用
     * @param file Docker save 生成的 ARM64 镜像归档
     * @return 后台导入任务快照
     * @throws IOException 无法暂存归档
     * @throws IllegalArgumentException 镜像引用或归档无效，或已有任务
     */
    public synchronized Map<String, Object> startArmBuildImport(String selectedImage, MultipartFile file) throws IOException {
        String reference = image(selectedImage);
        DockerRuntimePlatform.armReference(reference);
        return submitImport(reference, false, true, file);
    }

    /** 将通用镜像归档加载到本地 Docker。
     * @param file Docker save 归档
     * @return 后台导入任务
     * @throws IOException 暂存上传失败
     */
    public Map<String, Object> startImageImport(MultipartFile file) throws IOException {
        return submitImport(null, false, false, file);
    }

    /**
     * 直接暂存 HTTP 二进制请求体并加载通用 Docker 镜像。
     * @param name Docker save 归档名称
     * @param size 归档声明长度，未知为负数
     * @param input 请求体，暂存结束后关闭
     * @return 后台导入任务
     * @throws IOException 上传中断或暂存失败
     * @throws IllegalArgumentException 文件类型或大小不满足限制
     */
    public Map<String, Object> startImageImport(String name, long size, InputStream input) throws IOException {
        try (InputStream body = input) {
            return submitImport(null, false, false, false, name, size, body);
        }
    }

    /** 暂存 DBX 归档，后台提取允许的镜像后再交给 Docker。 */
    public Map<String, Object> startDbxImport(String name, long size, InputStream input) throws IOException {
        try (InputStream body = input) {
            return submitImport(null, false, false, true, name, size, body);
        }
    }

    private Map<String, Object> submitImport(String image, boolean javaImage, boolean armBuild, MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("请选择非空镜像归档");
        if (file.getSize() > MAX_UPLOAD_BYTES) throw new IllegalArgumentException("镜像包不能超过 4GB");
        try (InputStream body = file.getInputStream()) {
            return submitImport(image, javaImage, armBuild, false, file.getOriginalFilename(), file.getSize(), body);
        }
    }

    private Map<String, Object> submitImport(String image, boolean javaImage, boolean armBuild, boolean dbx,
            String name, long expected, InputStream input) throws IOException {
        if (name == null || name.length() > 255 || name.chars().anyMatch(Character::isISOControl)
                || !name.toLowerCase(java.util.Locale.ROOT).matches(".+\\.(tar|tar\\.gz|tgz)")) {
            throw new IllegalArgumentException("请选择 Docker save 生成的 .tar、.tar.gz 或 .tgz 镜像包");
        }
        if (expected == 0) throw new IllegalArgumentException("请选择非空镜像归档");
        if (expected > MAX_UPLOAD_BYTES) throw tooLarge();
        Job job;
        synchronized (this) {
            job = reserve("IMPORT", image, javaImage, armBuild);
            job.archiveName = name;
            job.dbx = dbx;
        }
        try {
            long size = 0;
            try (OutputStream output = Files.newOutputStream(job.archive)) {
                byte[] buffer = new byte[65536];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    size += length;
                    if (size > MAX_UPLOAD_BYTES) throw tooLarge();
                    output.write(buffer, 0, length);
                }
            }
            if (size == 0) throw new IllegalArgumentException("请选择非空镜像归档");
            if (expected > 0 && size != expected) throw new IOException("上传中断，接收的镜像包大小与声明不一致");
            synchronized (this) {
                executor.submit(() -> execute(job));
                return snapshot(job);
            }
        } catch (IOException | RuntimeException error) {
            synchronized (this) { jobs.remove(job.id); }
            remove(job.directory);
            throw error;
        }
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "镜像包不能超过 4 GiB");
    }

    void runImageMutation(Runnable operation) {
        if (!transfer.tryLock()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Docker 正在导入或导出镜像，请稍后再试");
        try { operation.run(); }
        finally { transfer.unlock(); }
    }

    /**
     * 后台导出指定的本地镜像，不访问镜像仓库。
     * @param selectedImage 镜像引用，留空使用内置默认镜像
     * @return 已接受的导出任务
     * @throws IOException 无法创建导出目录
     * @throws IllegalArgumentException 已有镜像任务或镜像引用无效
     */
    public synchronized Map<String, Object> startExport(String selectedImage) throws IOException {
        Job job = reserve("EXPORT", image(selectedImage), false, false);
        try {
            executor.submit(() -> execute(job));
            return snapshot(job);
        } catch (RuntimeException error) {
            jobs.remove(job.id);
            remove(job.directory);
            throw error;
        }
    }

    /** 查询最近镜像任务，刷新页面后可以继续查看后台进度。
     * @return 最新任务在前的任务快照，最多五个，保留24小时
     */
    public synchronized List<Map<String, Object>> list() {
        return listJobs(false, false);
    }

    /** 查询最近 Java 基础镜像导入任务。
     * @return 最新任务在前的任务快照
     */
    public synchronized List<Map<String, Object>> listJavaImports() {
        return listJobs(false, true);
    }

    /** 读取通用镜像归档的最近导入任务。
     * @return 最新任务在前的任务快照
     */
    public synchronized List<Map<String, Object>> listImageImports() {
        return listJobs(true, false);
    }

    private List<Map<String, Object>> listJobs(boolean generic, boolean javaImage) {
        prune();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Job job : jobs.values()) {
            if (generic == (job.image == null) && javaImage == job.javaImage) result.add(snapshot(job));
        }
        Collections.reverse(result);
        return result;
    }

    /** 查询单次任务。
     * @param id 服务返回的任务标识
     * @return 任务状态及 Docker 输出
     * @throws IllegalArgumentException 任务过期或不存在
     */
    public synchronized Map<String, Object> status(String id) { return snapshot(require(id)); }

    /** 获取成功导出的附件路径。
     * @param id 导出任务标识
     * @return 经过归属校验的镜像归档
     * @throws IllegalArgumentException 任务未完成、非导出任务或文件已失效
     */
    public synchronized Path download(String id) {
        Job job = require(id);
        if (!"EXPORT".equals(job.operation) || !"SUCCESS".equals(job.state) || !Files.isRegularFile(job.archive)) {
            throw new IllegalArgumentException("镜像导出未完成或文件已失效，请重新导出");
        }
        return job.archive;
    }

    private Job reserve(String operation, String image, boolean javaImage, boolean armBuild) throws IOException {
        prune();
        if (jobs.values().stream().anyMatch(job -> "RUNNING".equals(job.state))) {
            throw new IllegalArgumentException("已有镜像任务正在执行，请等待完成");
        }
        while (jobs.size() >= MAX_JOBS) {
            String oldest = jobs.keySet().iterator().next();
            remove(jobs.remove(oldest).directory);
        }
        Job job = new Job(operation, image, javaImage, armBuild, storage.staging());
        jobs.put(job.id, job);
        return job;
    }

    private void execute(Job job) {
        boolean keepArchive = false;
        transfer.lock();
        try {
            if ("EXPORT".equals(job.operation)) {
                Map<String, Object> inspected = inspect(job.image);
                if (!Boolean.TRUE.equals(inspected.get("present"))) throw new IllegalArgumentException(String.valueOf(inspected.get("message")));
            }
            Path archiveToLoad = job.archive;
            if (job.dbx) {
                archiveToLoad = job.directory.resolve("dbx-image.tar");
                DockerImageArchive.prepareDbx(job.archive, archiveToLoad, mapper);
            } else if (job.armBuild) {
                archiveToLoad = job.directory.resolve("arm64-image.tar");
                DockerImageArchive.prepareArm(job.archive, archiveToLoad, job.image, DockerRuntimePlatform.armReference(job.image), mapper);
            }
            List<String> command = "IMPORT".equals(job.operation)
                    ? Arrays.asList("docker", "image", "load", "--input", archiveToLoad.toString())
                    : Arrays.asList("docker", "image", "save", "--output", job.archive.toString(), job.image);
            RuntimeCommandRunner.Result result = runner.run(command, job.directory, 1800);
            synchronized (this) { job.output = result.getOutput(); }
            if (result.getExitCode() != 0) throw new IllegalStateException("Docker 镜像" + ("IMPORT".equals(job.operation) ? "导入" : "导出") + "失败，退出码 " + result.getExitCode());
            if ("IMPORT".equals(job.operation)) {
                if (job.image != null) {
                    Map<String, Object> inspected = job.armBuild ? inspectArmBuild(job.image) : inspectImage(job.image, job.javaImage);
                    if (!Boolean.TRUE.equals(inspected.get("ready"))) {
                        throw new IllegalArgumentException("归档已加载，但指定镜像尚未就绪：" + inspected.get("message") + " 已加载的其他镜像会保留，请核对镜像名称和版本。");
                    }
                    if (!loadedExpectedImage(result.getOutput(), inspected)) {
                        throw new IllegalArgumentException("归档已加载，但未包含指定的基础镜像；服务器上的同名镜像来自之前的初始化。请核对镜像包及镜像名称。");
                    }
                }
                if (artifacts != null) {
                    try {
                        artifacts.captureLoaded(result.getOutput());
                    } catch (IOException | RuntimeException error) {
                        throw new IOException("Docker 已加载镜像，但制品入库失败，请从镜像仓库重新保存：" + error.getMessage(), error);
                    }
                }
            } else {
                if (!Files.isRegularFile(job.archive) || Files.size(job.archive) == 0) throw new IOException("Docker 未生成有效镜像归档");
                synchronized (this) { job.archiveSize = Files.size(job.archive); }
                keepArchive = true;
            }
            if (!keepArchive) remove(job.directory);
            String message = keepArchive ? "基础镜像导出成功，请下载并在目标服务器导入。文件保留24小时或至平台重启，最多保留五个任务。"
                    : job.image == null ? "镜像导入成功。" : "基础镜像导入成功，已通过镜像元数据检查。";
            finish(job, "SUCCESS", message);
        } catch (RuntimeException | IOException error) {
            remove(job.directory);
            finish(job, "FAILED", error.getMessage());
        } finally {
            if (!keepArchive) remove(job.directory);
            transfer.unlock();
        }
    }

    private boolean loadedExpectedImage(String output, Map<String, Object> inspected) {
        Object tags = inspected.get("repoTags");
        String id = String.valueOf(inspected.get("id"));
        for (String line : output.split("\\r?\\n")) {
            String value = line.trim();
            if (value.equals("Loaded image ID: " + id)) return true;
            if (value.startsWith("Loaded image: ") && tags instanceof List
                    && ((List<?>) tags).contains(value.substring("Loaded image: ".length()))) return true;
        }
        return false;
    }

    private synchronized void finish(Job job, String state, String message) {
        job.state = state;
        job.message = message;
        job.updatedAt = Instant.now();
    }

    private Job require(String id) {
        prune();
        Job job = jobs.get(id);
        if (job == null) throw new IllegalArgumentException("镜像任务已过期或平台已重启，请重新操作");
        return job;
    }

    private void prune() {
        Instant cutoff = Instant.now().minusSeconds(RETENTION_SECONDS);
        jobs.values().removeIf(job -> {
            if (!"RUNNING".equals(job.state) && job.updatedAt.isBefore(cutoff)) {
                remove(job.directory);
                return true;
            }
            return false;
        });
    }

    private Map<String, Object> snapshot(Job job) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", job.id);
        result.put("image", job.image);
        result.put("armBuild", job.armBuild);
        result.put("archiveName", job.archiveName);
        result.put("operation", job.operation);
        result.put("state", job.state);
        result.put("message", job.message);
        result.put("output", job.output);
        result.put("archiveSize", job.archiveSize);
        result.put("updatedAt", job.updatedAt.toString());
        return result;
    }

    private String image(String selected) {
        String value = selected == null || selected.trim().isEmpty() ? DEFAULT_IMAGE : selected.trim();
        if (!IMAGE_REFERENCE.matcher(value).matches()) throw new IllegalArgumentException("基础镜像名称无效");
        return value;
    }


    private void remove(Path directory) {
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException error) { org.slf4j.LoggerFactory.getLogger(PythonBaseImageService.class).warn("无法清理基础镜像暂存文件 {}", path, error); }
            });
        } catch (IOException error) { if (Files.exists(directory)) org.slf4j.LoggerFactory.getLogger(PythonBaseImageService.class).warn("无法清理基础镜像暂存目录 {}", directory, error); }
    }

    /** 停止后台任务并清理本进程持有的镜像暂存文件。 */
    @PreDestroy
    public void close() {
        executor.shutdownNow();
        try { executor.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        synchronized (this) {
            for (Job job : jobs.values()) if (!"RUNNING".equals(job.state)) remove(job.directory);
        }
    }

    private static final class Job {
        private boolean dbx;
        private final String id = UUID.randomUUID().toString();
        private final String operation;
        private final boolean javaImage;
        private final boolean armBuild;
        private String archiveName;
        private final String image;
        private final Path directory;
        private final Path archive;
        private String state = "RUNNING";
        private String message = "正在处理基础镜像，请等待 Docker 执行完成。";
        private String output = "";
        private long archiveSize;
        private Instant updatedAt = Instant.now();

        private Job(String operation, String image, boolean javaImage, boolean armBuild, Path directory) {
            this.operation = operation;
            this.javaImage = javaImage;
            this.armBuild = armBuild;
            this.image = image;
            this.directory = directory;
            this.archive = directory.resolve(image == null ? "docker-image.tar" : "python-base-image.tar");
            if (image == null) this.message = "正在将镜像加载到 Docker…";
        }
    }
}
