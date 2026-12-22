package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.service.PythonDependencyRepository.PackageInfo;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

/** 仅允许一个构建任务。探测、断网构建和成品验证分别运行在干净的目标架构容器内。 */
@Service
public class WheelBuildService {
    private final PythonDependencyRepository repository;
    private final WheelhouseIndex index;
    private final ImageArtifactStore images;
    private final ProjectResourceStorage storage;
    private final RuntimeCommandRunner runner;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile Map<String,String> latest = Collections.emptyMap();

    public WheelBuildService(PythonDependencyRepository repository, WheelhouseIndex index, ImageArtifactStore images,
                             ProjectResourceStorage storage, RuntimeCommandRunner runner, ObjectMapper mapper) {
        this.repository = repository;
        this.index = index;
        this.images = images;
        this.storage = storage;
        this.runner = runner;
        this.mapper = mapper;
    }

    public Map<String,String> status() { return latest; }

    public synchronized Map<String,String> start(String file, String sha, String platform, boolean online) {
        if ("RUNNING".equals(latest.get("state"))) throw new IllegalArgumentException("已有 Wheel 构建任务正在运行");
        if (!Arrays.asList("linux/amd64", "linux/arm64").contains(platform) || !sha.matches("[a-f0-9]{64}")
                || !(file.endsWith(".tar.gz") || file.endsWith(".zip"))) throw new IllegalArgumentException("请选择源码包及目标架构");
        ProjectResourceStorage.validateName(file);
        Map<String,String> job = new LinkedHashMap<>();
        job.put("id", UUID.randomUUID().toString());
        job.put("fileName", file);
        job.put("platform", platform);
        job.put("state", "RUNNING");
        latest = job;
        executor.execute(() -> {
            Map<String,String> result = new LinkedHashMap<>(job);
            try {
                result.put("message", build(file, sha, platform, online));
                result.put("state", "SUCCESS");
            } catch (Exception failure) {
                String message = Objects.toString(failure.getMessage(), "构建失败");
                result.put("message", message.substring(Math.max(0, message.length() - 1200)));
                result.put("state", "FAILED");
            }
            latest = result;
        });
        return job;
    }

    String build(String file, String sha, String platform, boolean online) throws IOException {
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null) throw new IllegalArgumentException("仓库未配置");
            boolean pull = online && lease.autoPull;
            if (repository.packages().stream().noneMatch(p -> sha.equals(p.getId()))) {
                if (!pull) throw new IllegalArgumentException("本地无此源码，请开启联网搜索");
                index.collectSource(file, sha);
            }
            Path source = repository.download(sha);
            if (!file.equals(source.getFileName().toString())) throw new IOException("源码名称不匹配");
            Map<String,String> meta = PythonPackageArchive.inspect(source, file);
            if (!"SDIST".equals(meta.get("type"))) throw new IOException("需要源码包");
            DockerRuntimePlatform.NativeImage image = images.resolvePython(PythonBaseImageService.DEFAULT_IMAGE, platform);
            Path work = storage.staging();
            try {
                Path inputs = Files.createDirectory(work.resolve("inputs"));
                Path out = Files.createDirectory(work.resolve("out"));
                // staging 父目录仅服务进程可访问。容器以 nobody 身份仅写入单独的输出目录。
                if (!out.toFile().setWritable(true, false) && File.separatorChar == '/') throw new IOException("无法准备输出目录");
                Files.createDirectory(inputs.resolve("deps"));
                Files.copy(source, inputs.resolve(file));
                if (!sha.equals(ProjectResourceStorage.hash(inputs.resolve(file)))) throw new IOException("源码摘要已变化");
                try (InputStream script = new ClassPathResource("runtime/wheel-build.py").getInputStream()) {
                    Files.copy(script, inputs.resolve("build.py"));
                }
                resolve(image, inputs, file, pull);
                run(image, inputs, out, "build", file);
                Path wheel;
                try (Stream<Path> files = Files.list(out)) {
                    Path[] items = files.limit(2).toArray(Path[]::new);
                    if (items.length != 1) throw new IOException("源码必须生成一个 Wheel");
                    wheel = items[0];
                }
                String name = wheel.getFileName().toString();
                if (!name.endsWith(".whl") || !Files.isRegularFile(wheel, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(wheel) > PythonDependencyRepository.MAX_PACKAGE) throw new IOException("无效的构建产物");
                Map<String,String> built = PythonPackageArchive.inspect(wheel, name);
                if (!PythonPackageArchive.normalize(meta.get("name")).equals(PythonPackageArchive.normalize(built.get("name")))
                        || !meta.get("version").equals(built.get("version"))) throw new IOException("产物包名或版本与源码不符");
                run(image, inputs, out, "verify", name);
                repository.ingestBuiltWheel(wheel, Collections.singletonList(sha));
                return name;
            } finally {
                try (Stream<Path> paths = Files.walk(work)) {
                    paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) { }
                    });
                }
            }
        }
    }

    private void resolve(DockerRuntimePlatform.NativeImage image, Path inputs, String source, boolean pull) throws IOException {
        List<Map<String,String>> choices = new ArrayList<>();
        String last = "";
        boolean upstream = false;
        long total = 0;
        for (int step = 0; step < 96; step++) {
            mapper.writeValue(inputs.resolve("choices.json").toFile(), choices);
            JsonNode request = mapper.readTree(run(image, inputs, null, "probe", source));
            if (!request.has("name")) return;
            String name = WheelhouseIndex.project(request.path("name").asText());
            if (name == null) throw new IOException("构建依赖名称无效");
            String sha = request.path("sha").asText();
            if (!name.equals(last)) {
                last = name;
                upstream = false;
                choices.clear();
                for (PackageInfo item : repository.packages()) {
                    if (!"WHEEL".equals(item.getType()) || PythonDependencyRepository.derived(item)
                            || !name.equals(PythonPackageArchive.normalize(item.getName()))) continue;
                    Map<String,String> row = new HashMap<>();
                    row.put("fileName", item.getFileName());
                    row.put("sha256", item.getId());
                    row.put("requiresPython", item.getRequiresPython());
                    choices.add(row);
                }
            } else if (sha.isEmpty()) {
                if (upstream || !pull) throw new IOException("缺少兼容的构建依赖 " + request.path("requirement").asText()
                        + (pull ? "" : "，可开启联网搜索后重试"));
                choices = index.search(name);
                choices.removeIf(row -> "true".equals(row.get("conflict")));
                upstream = true;
            } else {
                String file = choices.stream().filter(c -> sha.equals(c.get("sha256"))).findFirst()
                        .orElseThrow(() -> new IOException("构建依赖选择无效")).get("fileName");
                ProjectResourceStorage.validateName(file);
                Path dest = inputs.resolve("deps").resolve(file);
                if (upstream) index.stageTool(name, file, sha, dest);
                else Files.copy(repository.download(sha), dest);
                if (!sha.equals(ProjectResourceStorage.hash(dest))) throw new IOException("构建依赖校验失败");
                total += Files.size(dest);
                if (total > 1024L * 1024 * 1024) throw new IOException("构建依赖超过 1 GiB");
                last = "";
                choices.clear();
            }
        }
        throw new IOException("构建依赖过多或存在版本冲突");
    }

    private String run(DockerRuntimePlatform.NativeImage image, Path inputs, Path out, String mode, String target) {
        if (inputs.toString().matches("(?s).*[,\r\n].*")) throw new IllegalArgumentException("构建路径无效");
        String container = "shipyard-wheel-" + UUID.randomUUID();
        List<String> cmd = new ArrayList<>(Arrays.asList("docker", "run", "--rm", "--pull", "never",
                "--platform", image.platform, "--name", container, "--network", "none", "--read-only",
                "--user", "65534:65534", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                "--memory", "2g", "--cpus", "2", "--pids-limit", "128", "--tmpfs", "/tmp:rw,exec,nosuid,size=1g",
                "--workdir", "/tmp", "-e", "HOME=/tmp", "--mount", "type=bind,src=" + inputs + ",dst=/inputs,readonly"));
        if (out != null) Collections.addAll(cmd, "--mount", "type=bind,src=" + out + ",dst=/out" + ("verify".equals(mode) ? ",readonly" : ""));
        Collections.addAll(cmd, "--entrypoint", "/usr/local/bin/python3", image.id, "-I", "-B", "/inputs/build.py", mode, target);
        RuntimeCommandRunner.Result result;
        try { result = runner.run(cmd, null, "build".equals(mode) ? 600 : 90); }
        catch (RuntimeException failure) {
            runner.run(Arrays.asList("docker", "rm", "-f", container), null, 15);
            throw failure;
        }
        if (result.getExitCode() != 0) throw new IllegalArgumentException("容器执行失败 " + result.getOutput());
        return result.getOutput().trim();
    }

    @PreDestroy public void close() { executor.shutdownNow(); }
}
