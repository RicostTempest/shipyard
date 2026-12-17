package com.windsoft.shipyard.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import javax.annotation.PreDestroy;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 使用断网临时容器将旧 uv 缓存异步迁移为带来源摘要的仓库资源
 */
@Service
public class PythonDependencyMigrationService {
    private static final String DEFAULT_IMAGE = "pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110";
    private final PythonDependencyRepository repository;
    private final ProjectResourceStorage storage;
    private final RuntimeCommandRunner runner;
    private final ObjectMapper mapper;
    private final Map<String, Map<String, Object>> jobs = new LinkedHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "dependency-cache-migration"); thread.setDaemon(true); return thread;
    });

    /**
     * 注入仓库、任务目录及容器执行器。
     * @param repository 受管依赖仓库
     * @param storage 隔离任务存储
     * @param runner 容器命令执行器
     * @param mapper 迁移结果与索引转换器
     */
    public PythonDependencyMigrationService(PythonDependencyRepository repository, ProjectResourceStorage storage,
            RuntimeCommandRunner runner, ObjectMapper mapper) {
        this.repository = repository; this.storage = storage; this.runner = runner; this.mapper = mapper;
    }

    /**
     * 以只读缓存挂载创建迁移任务，保持仓库路径稳定。
     * @param selectedImage 已导入的 Python 运行镜像，空值使用平台默认镜像
     * @return 后台任务初始状态
     * @throws IOException 任务目录或运行工具准备失败
     * @throws IllegalArgumentException 镜像、仓库或并发任务无效
     */
    public synchronized Map<String, Object> start(String selectedImage) throws IOException {
        String image = selectedImage == null || selectedImage.trim().isEmpty() ? DEFAULT_IMAGE : selectedImage.trim();
        if (!image.matches("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,250}")) throw new IllegalArgumentException("运行镜像名称无效");
        if (jobs.values().stream().anyMatch(job -> "RUNNING".equals(job.get("state")))) throw new IllegalArgumentException("已有缓存迁移正在执行");
        PythonDependencyRepository.Lease lease = repository.acquire();
        if (lease == null) throw new IllegalArgumentException("请先配置依赖仓库");
        Path work = null;
        try {
            if (!Files.isDirectory(lease.cache, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("旧依赖缓存目录不可用，无法执行迁移");
            }
            work = storage.staging();
            try (InputStream input = new ClassPathResource("runtime/dependency-cache-migrate.py").getInputStream()) {
                Files.copy(input, work.resolve("dependency-cache-migrate.py"));
            }
            while (jobs.size() >= 20) jobs.remove(jobs.keySet().iterator().next());
            Map<String, Object> job = new LinkedHashMap<>(); job.put("id", UUID.randomUUID().toString()); job.put("image", image);
            job.put("state", "RUNNING"); job.put("message", "已接受，正在准备缓存迁移"); job.put("updatedAt", Instant.now().toString());
            jobs.put(job.get("id").toString(), job);
            Path directory = work;
            try { executor.execute(() -> execute(job, directory, image, lease)); }
            catch (RejectedExecutionException error) { jobs.remove(job.get("id")); throw error; }
            return snapshot(job);
        } catch (IOException | RuntimeException error) { lease.close(); if (work != null) remove(work); throw error; }
    }

    /**
     * 返回最近迁移结果的独立副本，重启后不保留任务历史。
     * @return 最多20个任务及成功、跳过、失败明细
     */
    public synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>(); jobs.values().forEach(job -> result.add(snapshot(job)));
        Collections.reverse(result); return result;
    }

    private void execute(Map<String, Object> job, Path work, String image, PythonDependencyRepository.Lease lease) {
        String container = "shipyard-cache-migrate-" + job.get("id"); boolean attempted = false;
        try (PythonDependencyRepository.Lease collection = repository.acquireForWheelCollection()) {
            DockerRuntimePlatform.NativeImage runtime = DockerRuntimePlatform.requireNativeImage(runner, image);
            update(job, "RUNNING", "正在断网容器中校验来源摘要、RECORD 并重建 Wheel，原缓存只读", null);
            attempted = true;
            RuntimeCommandRunner.Result process = runner.run(Arrays.asList("docker", "run", "--rm", "--pull", "never", "--platform", runtime.platform, "--name", container,
                "--network", "none", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "128", "--memory", "2g", "--cpus", "2",
                "--mount", mount(work, "/work", false), "--mount", mount(lease.cache, "/uv-cache", true), "--workdir", "/work",
                "--entrypoint", "/usr/local/bin/python3", runtime.id, "/work/dependency-cache-migrate.py"), null, 1800);
            Path report = work.resolve("migration-result.json");
            if (process.getExitCode() != 0 || !Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS) || Files.size(report) > 8 * 1024 * 1024)
                throw new IllegalArgumentException("缓存转换未完成：" + process.getOutput());
            Map<String, Object> detail = mapper.readValue(report.toFile(), new TypeReference<Map<String, Object>>() { });
            List<Map<String, Object>> entries = mapper.convertValue(detail.remove("entries"), new TypeReference<List<Map<String, Object>>>() { });
            if (entries == null || entries.size() > 5000) throw new IllegalArgumentException("迁移资源数量超过限制");
            List<Map<String, Object>> errors = mapper.convertValue(detail.get("errors"), new TypeReference<List<Map<String, Object>>>() { });
            if (errors == null) errors = new ArrayList<>();
            Set<String> existing = new HashSet<>(); for (PythonDependencyRepository.PackageInfo info : repository.packages()) existing.add(info.getId());
            int imported = 0, duplicate = 0, failed = errors.size();
            for (Map<String, Object> entry : entries) {
                String name = Objects.toString(entry.get("fileName"), "");
                try {
                    ProjectResourceStorage.validateName(name);
                    Path wheel = work.resolve("wheels").resolve(name);
                    if (Files.isSymbolicLink(wheel) || !Files.isRegularFile(wheel, LinkOption.NOFOLLOW_LINKS)
                            || !Objects.equals(entry.get("sha256"), ProjectResourceStorage.hash(wheel))) throw new IllegalArgumentException("转换结果摘要不一致");
                    List<String> sourceHashes = mapper.convertValue(entry.get("sourceHashes"), new TypeReference<List<String>>() { });
                    PythonDependencyRepository.PackageInfo info = repository.ingestCache(wheel, sourceHashes);
                    if (existing.add(info.getId())) imported++; else duplicate++;
                } catch (IOException | RuntimeException error) {
                    failed++; if (errors.size() < 200) { Map<String, Object> item = new LinkedHashMap<>(); item.put("entry", name); item.put("reason", safe(error.getMessage())); errors.add(item); }
                }
            }
            detail.put("imported", imported); detail.put("duplicate", duplicate); detail.put("failed", failed); detail.put("errors", errors);
            String state = failed > 0 || ((Number) detail.getOrDefault("unreferenced", 0)).intValue() > 0 ? "PARTIAL" : "SUCCESS";
            update(job, state, "迁移完成：新增 " + imported + "，已存在 " + duplicate + "，失败 " + failed + "；原缓存已保留", detail);
        } catch (Exception error) { update(job, "FAILED", error.getMessage(), null); }
        finally {
            if (attempted) try { runner.run(Arrays.asList("docker", "rm", "-f", container), null, 15); } catch (RuntimeException ignored) { }
            lease.close(); remove(work);
        }
    }

    private synchronized void update(Map<String, Object> job, String state, String message, Map<String, Object> result) {
        job.put("state", state); job.put("message", safe(message)); job.put("updatedAt", Instant.now().toString()); if (result != null) job.put("result", result);
    }
    private Map<String, Object> snapshot(Map<String, Object> job) { return mapper.convertValue(job, new TypeReference<Map<String, Object>>() { }); }
    private static String safe(String text) {
        String value = Objects.toString(text, "缓存迁移失败").replaceAll("(?i)(https?://)[^\\s/@]+:[^\\s/@]+@", "$1[REDACTED]@")
            .replaceAll("(?i)((?:token|password|secret)[= :]+)[^\\s]+", "$1[REDACTED]");
        return value.length() > 12000 ? value.substring(value.length() - 12000) : value;
    }
    private static String mount(Path path, String destination, boolean readOnly) {
        String value = path.toAbsolutePath().toString();
        if (value.contains(",") || value.contains("\n") || value.contains("\r")) throw new IllegalArgumentException("挂载路径无效");
        return "type=bind,src=" + value + ",dst=" + destination + (readOnly ? ",readonly" : "");
    }
    private static void remove(Path work) {
        try (java.util.stream.Stream<Path> paths = Files.walk(work)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }
    /** 中断本服务创建的任务，由执行线程释放容器和仓库保护。 */
    @PreDestroy public void close() { executor.shutdownNow(); }
}
