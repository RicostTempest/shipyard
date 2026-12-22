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
 * @description 以临时容器异步检测指定版本在所选 Python 镜像中的离线依赖完整性
 */
@Service
public class PythonDependencyCheckService {
    @org.springframework.beans.factory.annotation.Autowired
    private ImageArtifactStore artifacts;
    private final PythonDependencyRepository repository;
    private final ProjectReleaseService releases;
    private final ProjectConsoleService console;
    private final ProjectResourceStorage storage;
    private final RuntimeCommandRunner runner;
    private final ObjectMapper mapper;
    private final Map<String, Map<String, Object>> jobs = new LinkedHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "dependency-check"); t.setDaemon(true); return t; });

    /**
     * 注入已有版本、运行镜像及受管任务存储。
     * @param repository 依赖资源和目录保护
     * @param releases 已有版本制品
     * @param console 项目运行镜像配置
     * @param storage 隔离暂存目录
     * @param runner 受限命令执行器
     * @param mapper 检测结果解析器
     */
    public PythonDependencyCheckService(PythonDependencyRepository repository, ProjectReleaseService releases,
            ProjectConsoleService console, ProjectResourceStorage storage, RuntimeCommandRunner runner, ObjectMapper mapper) {
        this.repository = repository; this.releases = releases; this.console = console; this.storage = storage; this.runner = runner; this.mapper = mapper;
    }

    /**
     * 为现有 Python 版本创建离线检测任务，不发布、不启动业务。
     * @param configId 项目标识
     * @param releaseId 版本标识
     * @param selectedImage 可选运行镜像，空值使用项目配置
     * @return 已接受的任务
     * @throws IOException 无法读取版本或创建隔离目录
     * @throws IllegalArgumentException 项目、镜像、仓库或并发数无效
     */
    public synchronized Map<String, Object> start(Long configId, Long releaseId, String selectedImage) throws IOException {
        return start(configId, releaseId, selectedImage, null);
    }

    /** 以打包时相同的架构和运行镜像检查离线依赖。 */
    public synchronized Map<String, Object> start(Long configId, Long releaseId, String selectedImage, String target) throws IOException {
        if (target != null && !"linux/arm64".equals(target) && !"linux/amd64".equals(target)) {
            throw new IllegalArgumentException("检测架构仅支持 linux/amd64 或 linux/arm64");
        }
        if (!"PYTHON".equals(console.profile(configId).getRuntime())) throw new IllegalArgumentException("仅 Python 服务支持依赖检测");
        Path source = releases.download(configId, releaseId);
        String image = selectedImage == null || selectedImage.trim().isEmpty()
            ? console.environment(configId, null).getOrDefault("PYTHON_IMAGE", "pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110") : selectedImage.trim();
        if (!image.matches("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,250}")) throw new IllegalArgumentException("运行镜像名称无效");
        if (jobs.values().stream().anyMatch(j -> "RUNNING".equals(j.get("state")))) throw new IllegalArgumentException("已有依赖检测正在执行，请稍后重试");
        while (jobs.size() >= 20) jobs.remove(jobs.keySet().iterator().next());
        PythonDependencyRepository.Lease lease = repository.acquire();
        if (lease == null) throw new IllegalArgumentException("请先配置依赖仓库");
        Path directory = null;
        try {
            directory = storage.staging(); Files.copy(source, directory.resolve("target.zip"));
            for (String helper : Arrays.asList("dependency-bundle.py", "dependency-repository-check.py")) {
                try (InputStream in = new ClassPathResource("runtime/" + helper).getInputStream()) { Files.copy(in, directory.resolve(helper)); }
            }
            Map<String, Object> job = new LinkedHashMap<>(); job.put("id", UUID.randomUUID().toString()); job.put("configId", configId.toString()); job.put("releaseId", releaseId.toString());
            job.put("targetPlatform", target); job.put("image", image); job.put("state", "RUNNING"); job.put("message", "等待镜像内离线检测"); job.put("updatedAt", Instant.now().toString());
            jobs.put((String)job.get("id"), job); Path work = directory;
            executor.submit(() -> execute(job, work, image, lease)); return new LinkedHashMap<>(job);
        } catch (IOException | RuntimeException error) { lease.close(); if (directory != null) remove(directory); throw error; }
    }

    /** 查询当前服务保留的最近20次检测，页面切换不终止任务。 @return 新任务在前的任务快照 */
    public synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>(); for (Map<String, Object> job : jobs.values()) result.add(new LinkedHashMap<>(job)); Collections.reverse(result); return result;
    }

    private void execute(Map<String, Object> job, Path work, String image, PythonDependencyRepository.Lease lease) {
        String container = "shipyard-dependency-check-" + job.get("id"); boolean attempted = false;
        try {
            DockerRuntimePlatform.NativeImage runtime = artifacts == null
                    ? DockerRuntimePlatform.requireBuildImage(runner, image, (String) job.get("targetPlatform"))
                    : artifacts.resolvePython(image, (String) job.get("targetPlatform"));
            List<String> command = new ArrayList<>(Arrays.asList("docker", "run", "--rm", "--pull", "never", "--platform", runtime.platform, "--name", container,
                "--network", "none", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "128", "--memory", "2g", "--cpus", "2",
                "--env", "UV_PYTHON_DOWNLOADS=never", "--env", "UV_CACHE_DIR=/tmp/shipyard-uv-cache", "--env", "UV_LINK_MODE=copy",
                "--mount", mount(work, "/work", false), "--mount", mount(lease.resources, "/wheel-resources", true),
                "--workdir", "/work", "--entrypoint", "/usr/local/bin/python3", runtime.id, "/work/dependency-repository-check.py"));
            update(job, "RUNNING", "正在 " + runtime.platform + " 断网容器内校验锁文件、包摘要和安装兼容性", null, null); attempted = true;
            RuntimeCommandRunner.Result result = runner.run(command, null, 900);
            Path report = work.resolve("check-result.json");
            if (result.getExitCode() != 0 || !Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS) || Files.size(report) > 2 * 1024 * 1024)
                throw new IllegalArgumentException("镜像内检测未完成：" + result.getOutput());
            Map<String, Object> detail = mapper.readValue(report.toFile(), new TypeReference<Map<String, Object>>() { });
            String state = Objects.toString(detail.get("state"));
            if (!Arrays.asList("SUCCESS", "MISSING", "FAILED").contains(state)) throw new IllegalArgumentException("检测结果格式无效");
            update(job, state, "SUCCESS".equals(state) ? "依赖齐全，离线安装及一致性校验通过" : "MISSING".equals(state) ? "缺少依赖资源，请上传后重新检测" : Objects.toString(detail.get("message"), "依赖安装或锁文件校验失败"), detail, result.getOutput());
        } catch (Exception error) { update(job, "FAILED", error.getMessage(), null, null); }
        finally {
            if (attempted) try { runner.run(Arrays.asList("docker", "rm", "-f", container), null, 15); } catch (RuntimeException ignored) { /* Preserve the detection result. */ }
            lease.close(); remove(work);
        }
    }
    private synchronized void update(Map<String, Object> job, String state, String message, Map<String, Object> result, String log) {
        job.put("state", state); job.put("message", safe(message)); job.put("updatedAt", Instant.now().toString());
        if (result != null) { result.remove("message"); job.put("result", result); }
        if (log != null) job.put("log", safe(log));
    }
    private static String safe(String text) {
        String value = text == null ? "依赖检测失败" : text.replaceAll("(?i)(https?://)[^\\s/@]+:[^\\s/@]+@", "$1[REDACTED]@").replaceAll("(?i)((?:token|password|secret)[= :]+)[^\\s]+", "$1[REDACTED]");
        return value.length() > 12000 ? value.substring(value.length() - 12000) : value;
    }
    private static String mount(Path source, String target, boolean readOnly) {
        String value = source.toAbsolutePath().toString();
        if (value.contains(",") || value.contains("\n") || value.contains("\r")) throw new IllegalArgumentException("挂载路径无效");
        return "type=bind,src=" + value + ",dst=" + target + (readOnly ? ",readonly" : "");
    }
    private static void remove(Path directory) {
        try (java.util.stream.Stream<Path> files = Files.walk(directory)) { files.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } }); } catch (IOException ignored) { }
    }
    /** 关闭服务时中断本服务创建的检测任务，由任务负责容器与暂存清理。 */
    @PreDestroy public void close() { executor.shutdownNow(); }
}
