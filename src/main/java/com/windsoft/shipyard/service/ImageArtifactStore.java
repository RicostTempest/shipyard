package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-12-17
 * @description 将单标签 Docker 归档与 Wheel 置于同一受管仓库，按摘要恢复缺失镜像
 */
@Service
@RequiredArgsConstructor
public class ImageArtifactStore {
    private static final String SHA = "[a-f0-9]{64}";
    private static final String TAG = "[A-Za-z0-9][A-Za-z0-9._/:-]{0,254}:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}";
    private final PythonDependencyRepository repository;
    private final RuntimeCommandRunner runner;
    private final ObjectMapper mapper;
    final ReentrantLock transfer = new ReentrantLock(true);

    /** 升级时只补录已存在的默认 Python 标签，不拉取或替换运行中的镜像。 */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void archiveInstalledRuntimes() {
        if (!repository.configured()) return;
        Thread worker = new Thread(this::backfill, "shipyard-runtime-archive");
        worker.setDaemon(true);
        worker.start();
    }

    void backfill() {
        String base = PythonBaseImageService.DEFAULT_IMAGE;
        for (String reference : Arrays.asList(base, DockerRuntimePlatform.armReference(base))) {
            try (PythonDependencyRepository.Lease lease = repository.acquire()) {
                if (lease == null) return;
                Artifact current = inspect(reference);
                if (current == null || (reference.endsWith("-arm64") && !"linux/arm64".equals(current.platform))) continue;
                if (list().stream().anyMatch(a -> reference.equals(a.reference) && current.imageId.equals(a.imageId)
                        && Files.isRegularFile(lease.resources.resolveSibling("images").resolve(a.sha256 + ".tar"), LinkOption.NOFOLLOW_LINKS))) continue;
                Artifact saved = capture(reference, current.imageId);
                org.slf4j.LoggerFactory.getLogger(getClass()).info("镜像制品已补录 {} {} {}", reference, saved.imageId, saved.sha256);
            } catch (IOException | RuntimeException error) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("无法补录镜像制品 {}：{}", reference, error.getMessage());
            }
        }
    }

    /** 单标签制品索引，保留同一标签的不同版本。 */
    @Data
    public static class Artifact {
        private String reference;
        private String imageId;
        private String platform;
        private String configId;
        private String sha256;
        private String qemuHost;
        private long size;
        private long savedAt;
    }

    private Path directory(PythonDependencyRepository.Lease lease) throws IOException {
        Path dir = lease.resources.resolveSibling("images");
        PythonDependencyRepository.noLinks(dir);
        Files.createDirectories(dir);
        return dir;
    }

    /** @return 按入库时间倒序排列的镜像制品 */
    public List<Artifact> list() throws IOException {
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            List<Artifact> entries = new ArrayList<>();
            if (lease == null) return entries;
            Path dir = directory(lease);
            try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.json")) {
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    if (name.matches(SHA + "\\.json")) entries.add(read(dir, name.substring(0, 64)));
                }
            }
            entries.sort(Comparator.comparingLong(Artifact::getSavedAt).reversed());
            return entries;
        }
    }

    private Artifact read(Path dir, String sha) throws IOException {
        if (sha == null || !sha.matches(SHA)) throw new IllegalArgumentException("镜像制品摘要无效");
        Path index = dir.resolve(sha + ".json");
        PythonDependencyRepository.noLinks(index);
        if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS) || Files.size(index) > 16384) {
            throw new IOException("镜像制品索引不存在或过大");
        }
        Artifact item = mapper.readValue(index.toFile(), Artifact.class);
        if (item == null || !sha.equals(item.sha256) || item.reference == null || !item.reference.matches(TAG)
                || item.imageId == null || !item.imageId.matches("sha256:" + SHA)
                || item.platform == null || !item.platform.matches("linux/[a-z0-9_]+")) {
            throw new IOException("镜像制品索引无效");
        }
        return item;
    }

    private Artifact inspect(String reference) throws IOException {
        RuntimeCommandRunner.Result result = runner.run(Arrays.asList("docker", "image", "inspect", "--format",
                "{{.Id}} {{.Os}}/{{.Architecture}} {{json .Config.Labels}}", reference), null, 30);
        String output = result.getOutput().trim();
        if (result.getExitCode() != 0) {
            if (output.contains("No such image") || output.contains("No such object")) return null;
            throw new IOException("Docker 无法检查镜像 " + reference);
        }
        String[] fields = output.split("\\s+", 3);
        if (fields.length < 2 || !fields[0].matches("sha256:" + SHA) || !fields[1].matches("linux/[a-z0-9_]+")) {
            throw new IOException("无法识别 Linux 镜像 " + reference);
        }
        Artifact item = new Artifact();
        item.reference = reference;
        item.imageId = fields[0];
        item.platform = fields[1];
        if (fields.length == 3) {
            String host = mapper.readTree(fields[2]).path("io.shipyard.qemu.host.architecture").asText();
            if (host.matches("amd64|arm64")) item.qemuHost = host;
        }
        return item;
    }

    /** 从 Docker 只导出选中的精确标签，避免恢复时同时改写其他镜像。 */
    public Artifact capture(String reference, String expectedId) throws IOException {
        if (reference == null || !reference.matches(TAG)) throw new IllegalArgumentException("只能保存带标签的镜像");
        transfer.lock();
        try {
            repository.ensureDefault();
            try (PythonDependencyRepository.Lease lease = repository.acquire()) {
                Path dir = directory(lease);
                Artifact item = inspect(reference);
                if (item == null || !item.imageId.equals(expectedId)) throw new IllegalArgumentException("镜像已变化，请刷新后重试");
                for (Artifact old : list()) {
                    if (reference.equals(old.reference) && item.imageId.equals(old.imageId) && intact(dir, old)) {
                        old.savedAt = System.currentTimeMillis();
                        publish(dir, old);
                        return old;
                    }
                }
                Path tmp = Files.createTempFile(dir, ".save-", ".tmp");
                try {
                    RuntimeCommandRunner.Result saved = runner.run(Arrays.asList("docker", "image", "save", "--output",
                            tmp.toString(), reference), null, 1800);
                    if (saved.getExitCode() != 0) throw new IOException("Docker 导出镜像失败 " + reference);
                    validate(tmp, item);
                    item.sha256 = ProjectResourceStorage.hash(tmp);
                    item.size = Files.size(tmp);
                    item.savedAt = System.currentTimeMillis();
                    Path target = dir.resolve(item.sha256 + ".tar");
                    PythonDependencyRepository.noLinks(target);
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    publish(dir, item);
                    return item;
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        } finally {
            transfer.unlock();
        }
    }

    private void publish(Path dir, Artifact item) throws IOException {
        Path tmp = Files.createTempFile(dir, ".index-", ".tmp");
        try {
            mapper.writeValue(tmp.toFile(), item);
            Files.move(tmp, dir.resolve(item.sha256 + ".json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void validate(Path file, Artifact item) throws IOException {
        JsonNode manifest = DockerImageArchive.readManifest(file, mapper);
        if (manifest == null || !manifest.isArray() || manifest.size() != 1) throw new IOException("镜像归档必须只包含一个镜像");
        JsonNode image = manifest.get(0);
        JsonNode tags = image.path("RepoTags");
        String config = image.path("Config").asText();
        String configId = config.matches("blobs/sha256/" + SHA) ? "sha256:" + config.substring(13)
                : config.matches(SHA + "[.]json") ? "sha256:" + config.substring(0, 64) : null;
        if (!tags.isArray() || tags.size() != 1 || !item.reference.equals(tags.get(0).asText())
                || configId == null || (item.configId != null && !item.configId.equals(configId))) {
            throw new IOException("镜像归档标签或配置摘要不匹配 " + item.reference);
        }
        item.configId = configId;
        // Docker Engine 经典存储返回配置摘要，containerd 存储可返回 OCI 清单摘要。
        if (!item.imageId.equals(configId)) {
            JsonNode index = DockerImageArchive.readEntry(file, "index.json", mapper);
            if (index == null || index.path("manifests").size() != 1
                    || !item.imageId.equals(index.path("manifests").path(0).path("digest").asText())) {
                throw new IOException("OCI 清单与 Docker 镜像 ID 不一致：" + item.reference);
            }
        }
    }

    private boolean intact(Path dir, Artifact item) throws IOException {
        Path file = dir.resolve(item.sha256 + ".tar");
        PythonDependencyRepository.noLinks(file);
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == item.size
                && ProjectResourceStorage.hash(file).equals(item.sha256);
    }

    /** 下载前验证归档完整性，目录迁移会保留原仓库。 */
    public Path download(String sha) throws IOException {
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null) throw new IllegalArgumentException("请先配置制品仓库");
            Path dir = directory(lease);
            Artifact item = read(dir, sha);
            if (!intact(dir, item)) throw new IOException("镜像制品缺失或 SHA-256 不匹配");
            return dir.resolve(sha + ".tar");
        }
    }

    /** 在发布前按 Docker 服务端架构恢复缺少的 Python 基础镜像。 */
    public void prepareNativePython(String reference) throws IOException {
        String image = reference == null || reference.trim().isEmpty() ? PythonBaseImageService.DEFAULT_IMAGE : reference.trim();
        if (repository.configured()) ensurePresent(image, DockerRuntimePlatform.daemon(runner).reference());
    }

    /** 按摘要恢复，禁止覆盖同名不同内容的已加载镜像。 */
    public Artifact restore(String sha) throws IOException {
        transfer.lock();
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null) throw new IllegalArgumentException("请先配置制品仓库");
            Path dir = directory(lease);
            Artifact item = read(dir, sha);
            if (!intact(dir, item)) throw new IOException("镜像制品缺失或 SHA-256 不匹配：" + item.reference);
            Path file = dir.resolve(sha + ".tar");
            validate(file, item);
            Artifact current = inspect(item.reference);
            if (current == null) {
                RuntimeCommandRunner.Result loaded = runner.run(Arrays.asList("docker", "image", "load", "--input",
                        file.toString()), null, 1800);
                if (loaded.getExitCode() != 0) throw new IOException("镜像制品恢复失败：" + item.reference);
                current = inspect(item.reference);
            }
            if (current == null || !(item.imageId.equals(current.imageId) || current.imageId.equals(item.configId)) || !item.platform.equals(current.platform)) {
                throw new IllegalArgumentException("Docker 标签与制品不一致，请检查当前镜像：" + item.reference);
            }
            return item;
        } finally {
            transfer.unlock();
        }
    }

    /** 仅恢复匹配目标架构的缺失标签，Docker 不可访问时不尝试加载。 */
    void ensurePresent(String reference, String platform) throws IOException {
        if (reference.lastIndexOf(':') <= reference.lastIndexOf('/') && !reference.contains("@")) reference += ":latest";
        if (!reference.matches(TAG)) return;
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null || inspect(reference) != null) return;
            for (Artifact item : list()) {
                if (reference.equals(item.reference) && platform.equals(item.platform)) {
                    restore(item.sha256);
                    return;
                }
            }
        }
    }

    DockerRuntimePlatform.NativeImage resolvePython(String image, String target) throws IOException {
        DockerRuntimePlatform host = DockerRuntimePlatform.daemon(runner);
        String platform = target == null ? host.reference() : target;
        boolean crossArm = "linux/arm64".equals(platform) && "amd64".equals(host.architecture);
        String tag = crossArm ? DockerRuntimePlatform.armReference(image) : image;
        if (tag.lastIndexOf(':') <= tag.lastIndexOf('/') && !tag.contains("@")) tag += ":latest";
        ensurePresent(tag, platform);
        DockerRuntimePlatform.NativeImage runtime = DockerRuntimePlatform.requireBuildImage(runner, image,
                platform.equals(host.reference()) ? null : target);
        if (crossArm) {
            RuntimeCommandRunner.Result probe = runner.run(Arrays.asList("docker", "run", "--rm", "--pull", "never",
                    "--platform", platform, "--network", "none", "--read-only", "--cap-drop", "ALL",
                    "--security-opt", "no-new-privileges", "--memory", "256m", "--pids-limit", "32",
                    "--entrypoint", "/usr/local/bin/python3", runtime.id, "-I", "-B", "-c",
                    "import platform,sys;sys.exit(platform.machine() not in ('aarch64','arm64'))"), null, 45);
            if (probe.getExitCode() != 0) {
                throw new IllegalArgumentException("ARM64 Python 启动检测失败，请核对 QEMU 模拟器及兼容镜像 " + tag + "：" + probe.getOutput());
            }
        }
        return runtime;
    }

    void captureExisting(String reference) throws IOException {
        Artifact item = inspect(reference);
        if (item == null) throw new IOException("已加载的镜像不存在：" + reference);
        capture(reference, item.imageId);
    }

    void captureLoaded(String output) throws IOException {
        for (String line : output.split("\\R")) {
            if (!line.startsWith("Loaded image: ")) continue;
            String tag = line.substring("Loaded image: ".length()).trim();
            if (!tag.matches(TAG)) continue;
            captureExisting(tag);
        }
    }
}
