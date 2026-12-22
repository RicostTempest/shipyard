package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.ProjectConsoleSettings.ProjectProfile;
import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import javax.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 使用既有运行镜像按需生成不含依赖、完整或增量依赖包，提供有界异步下载任务
 */
@Service
public class PythonDependencyExportService {
    @org.springframework.beans.factory.annotation.Autowired
    private ImageArtifactStore artifacts;
    private final ProjectReleaseService releases;
    private final ProjectConsoleService console;
    private final ProjectResourceStorage storage;
    private final RuntimeCommandRunner runner;
    @org.springframework.beans.factory.annotation.Autowired
    private PythonDependencyRepository repository;
    private final com.fasterxml.jackson.databind.ObjectMapper jsonMapper = new com.fasterxml.jackson.databind.ObjectMapper();
    private final ExecutorService executor;
    private final Map<String,ExportJob> jobs = new LinkedHashMap<>();

    /**
     * 创建不依赖宿主机 Python 的版本依赖导出器。
     * @param releases 版本归属及摘要验证
     * @param console 云端项目参数
     * @param storage 受限暂存目录
     * @param runner 有界参数数组命令执行器
     * @param concurrency 每个中心同时执行的版本包导出任务数，必须为正数
     * @throws IllegalArgumentException 并发数小于一
     */
    public PythonDependencyExportService(ProjectReleaseService releases, ProjectConsoleService console,
            ProjectResourceStorage storage, RuntimeCommandRunner runner,
            @Value("${app.python-dependency-export.concurrency}") int concurrency) {
        this.releases=releases; this.console=console; this.storage=storage; this.runner=runner;
        CustomizableThreadFactory threadFactory = new CustomizableThreadFactory("dependency-export-");
        threadFactory.setDaemon(true);
        executor = Executors.newFixedThreadPool(concurrency, threadFactory);
    }

    /**
     * 创建三种依赖模式的下载任务，不修改既有版本或启动业务。
     * @param configId 项目主键
     * @param releaseId 目标版本主键
     * @param mode NONE 不携带、FULL 全量或 DELTA 增量
     * @param baseReleaseId 增量所需前置版本
     * @return 任务公开状态
     * @throws IOException 源版本读取或暂存失败
     * @throws IllegalArgumentException 版本、模式或镜像无效
     */
    public synchronized Map<String,Object> start(Long configId,Long releaseId,String mode,Long baseReleaseId) throws IOException {
        return start(configId, releaseId, mode, baseReleaseId, null);
    }

    /** 为指定架构提交依赖导出任务，工作线程全忙时排队等待。
     * @param configId 项目主键
     * @param releaseId 目标版本主键
     * @param mode NONE 不携带、FULL 全量或 DELTA 增量
     * @param baseReleaseId 增量所需前置版本
     * @param targetPlatform 可选 linux/amd64 或 linux/arm64，旧客户端省略时使用 Docker 原生平台
     * @return 任务公开状态
     * @throws IOException 源版本读取或暂存失败
     * @throws IllegalArgumentException 版本、模式、平台或镜像无效
     */
    public synchronized Map<String,Object> start(Long configId, Long releaseId, String mode, Long baseReleaseId,
            String targetPlatform) throws IOException {
        if (targetPlatform != null && ("NONE".equals(mode)
                || !("linux/amd64".equals(targetPlatform) || "linux/arm64".equals(targetPlatform)))) {
            throw new IllegalArgumentException("全量和增量依赖支持指定 linux/amd64 或 linux/arm64 导出");
        }
        if (!Arrays.asList("NONE","FULL","DELTA").contains(mode)) throw new IllegalArgumentException("依赖模式只能为 NONE、FULL 或 DELTA");
        Path target=releases.download(configId,releaseId);
        if ("DELTA".equals(mode) && (baseReleaseId==null || baseReleaseId.equals(releaseId))) throw new IllegalArgumentException("增量下载请选择不同的前置版本和目标版本");
        Path base="DELTA".equals(mode)?releases.download(configId,baseReleaseId):null;
        ProjectProfile profile=console.profile(configId);
        if (!"NONE".equals(mode) && !"PYTHON".equals(profile.getRuntime())) throw new IllegalArgumentException("仅 Python 服务支持携带依赖下载");
        Map<String,String> env="NONE".equals(mode)?Collections.emptyMap():console.environment(configId,null);
        String image=env.getOrDefault("PYTHON_IMAGE","pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110");
        if (!image.matches("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,250}")) throw new IllegalArgumentException("Python 运行镜像名称无效");
        cleanupExpired();
        if (jobs.size()>=20) throw new IllegalArgumentException("下载任务过多，请稍后重试；资源保留24小时");
        ExportJob job=new ExportJob(); job.id=UUID.randomUUID().toString(); job.configId=configId; job.releaseId=releaseId;
        job.mode = mode;
        job.targetPlatform = targetPlatform;
        job.directory = storage.staging();
        String platformSuffix = targetPlatform == null ? "" : "-" + DockerRuntimePlatform.parse(targetPlatform).architecture;
        job.fileName = target.getFileName().toString().replaceFirst("\\.zip$", "")
                + "-" + mode.toLowerCase(Locale.ROOT) + platformSuffix + ".zip";
        try {
            Files.copy(target,job.directory.resolve("target.zip"));
            if (base!=null) Files.copy(base,job.directory.resolve("base.zip"));
            copyHelper(job.directory, "dependency-bundle.py");
            jobs.put(job.id,job);
            executor.execute(() -> collect(job, image));
            return view(job);
        } catch (IOException | RuntimeException failure) { removeDirectory(job.directory); jobs.remove(job.id); throw failure; }
    }

    /**
     * 读取当前服务实例中的导出状态，不返回路径或凭据。
     * @param configId 所属项目
     * @param id 任务标识
     * @return 阶段、消息及是否可下载
     */
    public synchronized Map<String,Object> status(Long configId,String id) { return view(require(configId,id)); }

    /**
     * 获取完成且摘要未变的依赖 ZIP。
     * @param configId 所属项目
     * @param id 导出任务标识
     * @return 可下载文件
     * @throws IOException 文件读取失败
     * @throws IllegalArgumentException 未完成、过期或文件被修改
     */
    public synchronized Path download(Long configId,String id) throws IOException {
        ExportJob job=require(configId,id);
        if (!"SUCCESS".equals(job.state)) throw new IllegalArgumentException("依赖收集尚未成功，请先查看任务结果");
        Path result=job.directory.resolve(job.fileName);
        if (!Files.isRegularFile(result,LinkOption.NOFOLLOW_LINKS) || !Objects.equals(job.sha256,ProjectResourceStorage.hash(result))) throw new IllegalArgumentException("导出资源缺失或已修改，请重新收集");
        return result;
    }

    private void collect(ExportJob job, String image) {
        synchronized (this) {
            if (executor.isShutdown()) return;
            job.active = true;
            update(job, "RUNNING", "正在确认运行镜像与依赖来源");
        }
        String container="shipyard-dependencies-"+job.id;
        String failure = null;
        boolean containerAttempted=false;
        PythonDependencyRepository.Lease lease=null;
        try {
            if (repository!=null && !"NONE".equals(job.mode)) lease=repository.acquire();
            if (!"NONE".equals(job.mode) && lease == null) {
                throw new IllegalArgumentException("请先配置受管 wheel 仓库，再导出完整或增量依赖包");
            }
            boolean online = lease != null && lease.autoPull;
            if ("NONE".equals(job.mode)) {
                boolean plain;
                try(java.util.zip.ZipFile archive=new java.util.zip.ZipFile(job.directory.resolve("target.zip").toFile())) {
                    com.fasterxml.jackson.databind.JsonNode manifest;
                    try(InputStream input=archive.getInputStream(archive.getEntry("manifest.json"))) {manifest=jsonMapper.readTree(input);}
                    plain=!manifest.hasNonNull("dependencies");
                }
                if(plain) {
                        Files.move(job.directory.resolve("target.zip"),job.directory.resolve(job.fileName));
                        Files.deleteIfExists(job.directory.resolve("dependency-bundle.py"));
                        job.sha256=ProjectResourceStorage.hash(job.directory.resolve(job.fileName));
                        update(job,"SUCCESS","不携带依赖的版本包已准备完成");return;
                }
            }
            DockerRuntimePlatform.NativeImage runtime = artifacts == null
                    ? DockerRuntimePlatform.requireBuildImage(runner, image, job.targetPlatform)
                    : artifacts.resolvePython(image, job.targetPlatform);
            List<String> command=new ArrayList<>(Arrays.asList("docker","run","--rm","--pull","never","--platform",runtime.platform,"--name",container,"--cap-drop","ALL","--security-opt","no-new-privileges","--pids-limit","128","--memory","2g","--cpus","2","--env","UV_PYTHON_DOWNLOADS=never","--mount",mount(job.directory,"/work",false),"--workdir","/work"));
            if (!online) command.addAll(Arrays.asList("--network","none"));
            if (lease!=null) {
                command.addAll(Arrays.asList("--mount", mount(lease.resources, "/wheel-resources", true),
                        "--env", "UV_CACHE_DIR=/tmp/shipyard-uv-cache"));
            }
            command.addAll(Arrays.asList("--entrypoint","/usr/local/bin/python3",runtime.id,"/work/dependency-bundle.py","--mode",job.mode,"--image-id",runtime.id));
            if (!online) command.add("--offline");
            update(job,"RUNNING","正在为 " + runtime.platform + (online ? " 收集依赖，可联网补齐" : " 收集离线依赖，缺失时将终止"));
            containerAttempted=true;
            RuntimeCommandRunner.Result result=runner.run(command,null,900);
            if (result.getExitCode() != 0) {
                String output = safeError(result.getOutput());
                if (job.targetPlatform != null && output.toLowerCase(Locale.ROOT).contains("exec format error")) {
                    throw new IllegalArgumentException("当前 Docker 无法运行 " + runtime.platform
                            + " 容器。请启用对应架构的模拟或在同架构节点执行。\n" + output);
                }
                if (lease != null && !online && output.contains("离线依赖收集失败")) {
                    output += "\n可在依赖仓库启用「允许容器自动拉取缺失依赖」，或上传目标架构的锁定分发包后重试。";
                }
                throw new IllegalArgumentException(output);
            }
            Path file=job.directory.resolve("result.zip");
            if (!Files.isRegularFile(file) || Files.size(file)>500L*1024*1024) throw new IllegalArgumentException("依赖包未生成或超过 500 MiB，请检查依赖与日志");
            Set<String> conflicts = new TreeSet<>();
            if (lease != null) {
                Set<String> derivedNames = ingestDerivedExportWheels(job.directory, conflicts);
                conflicts.addAll(repository.ingestForExport(job.directory.resolve("downloaded-distributions"), derivedNames));
            }
            Files.move(file,job.directory.resolve(job.fileName)); job.sha256=ProjectResourceStorage.hash(job.directory.resolve(job.fileName));
            try(java.util.stream.Stream<Path> generated=Files.list(job.directory)){generated.filter(p -> !p.getFileName().toString().equals(job.fileName)).forEach(PythonDependencyExportService::removePath);}
            String message = "依赖收集完成，可下载；导入时仍会校验环境、摘要及增量前置版本";
            if (!conflicts.isEmpty()) {
                String examples = conflicts.stream().limit(3).collect(java.util.stream.Collectors.joining("、"));
                message += "。共享依赖仓库跳过 " + conflicts.size() + " 个同名、摘要不同的分发包（"
                        + examples + (conflicts.size() > 3 ? " 等" : "") + "），已保留原仓库文件。";
            }
            update(job, "SUCCESS", message);
        } catch(Exception ex) { failure = safeError(ex.getMessage()); }
        finally {
            if (containerAttempted) {
                boolean interrupted = Thread.interrupted();
                try {
                    runner.run(Arrays.asList("docker", "rm", "-f", container), null, 15);
                } catch (RuntimeException ignored) {
                    // Cleanup must preserve the original export result.
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
            if (failure != null) {
                if (containerAttempted && lease != null && lease.autoPull) {
                    try {
                        int count = recoverCompleted(job.directory);
                        if (count > 0) failure += "\n已保留 " + count + " 个通过校验的 Wheel，可在重试时复用。";
                    } catch (IOException | RuntimeException error) {
                        failure += "\n部分依赖未入库：" + safeError(error.getMessage());
                    }
                }
                update(job, "FAILED", failure);
            }
            if (lease != null) lease.close();
            synchronized (this) {
                if ("FAILED".equals(job.state) || executor.isShutdown()) removeDirectory(job.directory);
                job.active = false;
            }
        }
    }
    private int recoverCompleted(Path work) throws IOException {
        Path receipts = work.resolve("downloaded-receipts");
        if (!Files.isDirectory(receipts, LinkOption.NOFOLLOW_LINKS)) return 0;
        PythonDependencyRepository.noLinks(receipts);
        int count = 0;
        try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(receipts, "*.json")) {
            for (Path file : files) {
                if (count >= 5000 || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16384) continue;
                com.fasterxml.jackson.databind.JsonNode entry = jsonMapper.readTree(file.toFile());
                String sha = entry.path("sha256").asText();
                String name = entry.path("fileName").asText();
                if (!sha.matches("[a-f0-9]{64}") || !(sha + ".json").equals(file.getFileName().toString())
                        || !entry.path("sourceHashes").isArray()) continue;
                ProjectResourceStorage.validateName(name);
                List<String> hashes = jsonMapper.convertValue(entry.path("sourceHashes"),
                        new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { });
                if (!(hashes.isEmpty() ? "COLLECTED" : "BUILT").equals(entry.path("origin").asText())) continue;
                try {
                    repository.ingestCompletedWheel(work.resolve("downloaded").resolve(name), sha, hashes);
                    count++;
                } catch (PythonDependencyRepository.PackageNameConflictException conflict) {
                    // Preserve the original package, as on a successful export.
                }
            }
        }
        return count;
    }

    private static void copyHelper(Path work, String name) throws IOException {
        try (InputStream input = new ClassPathResource("runtime/" + name).getInputStream()) {
            Files.copy(input, work.resolve(name));
        }
    }

    private Set<String> ingestDerivedExportWheels(Path work, Set<String> conflicts) throws IOException {
        Path manifest = work.resolve("downloaded-wheel-provenance.json");
        if (!Files.exists(manifest, LinkOption.NOFOLLOW_LINKS)) return Collections.emptySet();
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) || Files.size(manifest) > 2 * 1024 * 1024) {
            throw new IOException("导出的 Wheel 来源清单无效");
        }
        com.fasterxml.jackson.databind.JsonNode entries = jsonMapper.readTree(manifest.toFile());
        if (entries == null || !entries.isArray() || entries.size() > 5000) throw new IOException("导出的 Wheel 来源清单无效");
        Path distributions = work.resolve("downloaded-distributions");
        if (!Files.isDirectory(distributions, LinkOption.NOFOLLOW_LINKS)) throw new IOException("收集目录缺失");
        Set<String> derivedNames = new HashSet<>();
        for (com.fasterxml.jackson.databind.JsonNode entry : entries) {
            String name = entry.path("fileName").asText();
            ProjectResourceStorage.validateName(name);
            Path wheel = distributions.resolve(name);
            if (!name.endsWith(".whl") || !Files.isRegularFile(wheel, LinkOption.NOFOLLOW_LINKS)
                    || !ProjectResourceStorage.hash(wheel).equals(entry.path("sha256").asText())) {
                throw new IOException("导出 Wheel 摘要不匹配：" + name);
            }
            List<String> sourceHashes = jsonMapper.convertValue(entry.path("sourceHashes"),
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { });
            if (!derivedNames.add(name) || !"BUILT".equals(entry.path("origin").asText())) {
                throw new IOException("导出的 Wheel 来源清单无效：" + name);
            }
            try { repository.ingestBuiltWheel(wheel, sourceHashes); }
            catch (PythonDependencyRepository.PackageNameConflictException ex) { conflicts.add(name); }
        }
        return derivedNames;
    }

    private synchronized void update(ExportJob job,String state,String message) { job.state=state; job.message=message; job.updatedAt=Instant.now().toString(); }
    private ExportJob require(Long configId,String id) {
        cleanupExpired();
        ExportJob job=jobs.get(id);
        if(job==null || !job.configId.equals(configId)) throw new IllegalArgumentException("导出任务不存在、已过期或服务已重启，请重新收集");
        return job;
    }
    private Map<String,Object> view(ExportJob j) {
        Map<String,Object> result=new LinkedHashMap<>(); result.put("id",j.id);result.put("releaseId",j.releaseId.toString());result.put("mode",j.mode);
        result.put("state",j.state);result.put("message",j.message);result.put("fileName",j.fileName);result.put("createdAt",j.createdAt);result.put("updatedAt",j.updatedAt);result.put("sha256",j.sha256);return result;
    }
    private static String mount(Path p,String dest,boolean readOnly) { String source=p.toAbsolutePath().toString();if(source.contains(",")||source.contains("\n")||source.contains("\r"))throw new IllegalArgumentException("挂载路径包含不支持的字符");return "type=bind,src="+source+",dst="+dest+(readOnly?",readonly":""); }
    private static String safeError(String text) { String s=text==null?"依赖收集失败":text.replaceAll("(?i)(https?://)[^\\s/@]+:[^\\s/@]+@","$1[REDACTED]@").replaceAll("(?i)((?:token|password|secret)[= :]+)[^\\s]+","$1[REDACTED]");return s.length()>1800?s.substring(s.length()-1800):s; }
    private void cleanupExpired() { Iterator<ExportJob> it=jobs.values().iterator();while(it.hasNext()){ExportJob j=it.next();if(!"RUNNING".equals(j.state)&&Instant.parse(j.updatedAt).isBefore(Instant.now().minusSeconds(86400))){removeDirectory(j.directory);it.remove();}} }
    private static void removePath(Path file) { if(Files.isDirectory(file,LinkOption.NOFOLLOW_LINKS))removeDirectory(file);else try{Files.deleteIfExists(file);}catch(IOException ignored){ } }
    private static void removeDirectory(Path directory) { try(java.util.stream.Stream<Path> paths=Files.walk(directory)){paths.sorted(Comparator.reverseOrder()).forEach(p->{try{Files.deleteIfExists(p);}catch(IOException ignored){ }});}catch(IOException ignored){ } }
    /** 服务关闭时取消待执行和正在执行的导出，并清理各任务的临时文件。 */
    @PreDestroy
    public synchronized void close() {
        executor.shutdownNow();
        for (ExportJob job : jobs.values()) {
            if (!job.active) removeDirectory(job.directory);
        }
    }

    private static class ExportJob {
        final long createdAt = System.currentTimeMillis();
        String id, mode, targetPlatform, fileName, sha256;
        // Keep the existing active state for clients that poll until completion.
        String state = "RUNNING";
        String message = "等待空闲打包线程";
        String updatedAt = Instant.now().toString();
        Long configId, releaseId;
        Path directory;
        boolean active;
    }
}
