package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 管理宿主机 Python 依赖资源、内容摘要、共享缓存及仓库使用策略
 */
@Service
public class PythonDependencyRepository {
    private static final long MAX_PACKAGE = 500L * 1024 * 1024;
    private final Path settingsFile;
    private final ObjectMapper mapper;
    private Settings settings = new Settings();
    private int readers;
    private boolean platformMigration;
    private Map<String, Object> relocation;
    private static final List<String> STORAGE_FOLDERS = Arrays.asList("packages", "index", "cache");
    private final ReentrantLock wheelCollection = new ReentrantLock(true);

    /**
     * 加载仓库策略；仓库索引与策略作为文件资源保存，不依赖 Python 进程。
     * @param settingsFile 平台本地仓库策略文件
     * @param mapper 元数据序列化器
     * @throws IOException 策略文件损坏或无法读取
     */
    public PythonDependencyRepository(@Value("${app.dependency-repository.settings-file:${app.resource-root:${user.dir}}/db/dependency-repository.json}") String settingsFile, ObjectMapper mapper) throws IOException {
        this.settingsFile = Paths.get(settingsFile).toAbsolutePath().normalize(); this.mapper = mapper;
        noLinks(this.settingsFile);
        if (Files.exists(this.settingsFile)) {
            if (Files.size(this.settingsFile) > 65536) throw new IOException("依赖仓库策略文件过大");
            settings = mapper.readValue(this.settingsFile.toFile(), Settings.class);
            if (settings == null || settings.getDirectory() == null || settings.getDirectory().isEmpty()) throw new IOException("依赖仓库策略无效");
            validateDirectory(settings.getDirectory(), false);
        }
    }

    /**
     * 查询策略、存储状态及资源统计，目录暂时不可达时仍可重新配置。
     * @return 仓库设置、资源数、占用和可用空间
     * @throws IOException 无法读取资源索引
     */
    public synchronized Map<String, Object> overview() throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("directory", settings.getDirectory()); out.put("autoPull", settings.isAutoPull()); out.put("configured", configured());
        out.put("available", false); out.put("writable", false); out.put("packageCount", 0); out.put("packageBytes", 0L); out.put("cacheBytes", 0L); out.put("freeBytes", 0L);
        out.put("activeTasks", readers);
        if (configured()) {
            try {
                Path root = validateDirectory(settings.getDirectory(), true); List<PackageInfo> packages = packages();
                out.put("available", true); out.put("writable", Files.isWritable(root)); out.put("packageCount", packages.size());
                out.put("packageBytes", packages.stream().mapToLong(PackageInfo::getSize).sum());
                out.put("cacheBytes", directoryBytes(root.resolve("cache"))); out.put("freeBytes", Files.getFileStore(root).getUsableSpace());
            } catch (IllegalArgumentException ex) { out.put("problem", ex.getMessage()); }
        }
        return out;
    }

    /**
     * 保存后续依赖任务及 Python 发布使用的策略；切换目录不会移动或删除旧资源。
     * @param input 已存在的服务器目录及自动拉取策略
     * @return 保存后的仓库状态
     * @throws IOException 目录或策略写入失败
     * @throws IllegalArgumentException 目录不安全、不可写或任务正在使用仓库
     */
    public synchronized Map<String, Object> configure(Settings input) throws IOException {
        requireIdle();
        saveSettings(input);
        return overview();
    }

    private void saveSettings(Settings input) throws IOException {
        if (input == null) throw new IllegalArgumentException("请填写依赖仓库设置");
        Path directory = validateDirectory(input.getDirectory(), true);
        if (!Files.isWritable(directory)) throw new IllegalArgumentException("依赖仓库目录不可写");
        for (String name : STORAGE_FOLDERS) { Path child = directory.resolve(name); noLinks(child); Files.createDirectories(child); }
        noLinks(settingsFile); Files.createDirectories(settingsFile.getParent()); noLinks(settingsFile.getParent());
        Settings value = new Settings(); value.setDirectory(directory.toString()); value.setAutoPull(input.isAutoPull());
        Path temporary = Files.createTempFile(settingsFile.getParent(), "dependency-settings-", ".tmp");
        try { mapper.writeValue(temporary.toFile(), value); replace(temporary, settingsFile); settings = value; } finally { Files.deleteIfExists(temporary); }
    }

    /**
     * 为首次受管 Python 发布创建默认仓库，优先使用已保存的目录和策略。
     * @throws IOException 默认目录或策略无法写入
     * @throws IllegalArgumentException 默认仓库路径不安全
     */
    public synchronized void ensureDefault() throws IOException {
        if (configured()) return;
        Path directory = validateDirectory(settingsFile.resolveSibling("dependency-repository").toString(), false);
        Files.createDirectories(directory);
        Settings initial = new Settings();
        initial.setDirectory(directory.toString());
        configure(initial);
    }

    /**
     * 校验目标镜像生成的依赖快照，将选中的标准 Wheel 登记为可下载资源。
     * @param snapshot 本次发布的隔离收集目录
     * @return 可离线挂载的项目返回 true，使用原安装流程的项目返回 false
     * @throws IOException 资源、摘要或清单不一致，或索引写入失败
     * @throws IllegalArgumentException Wheel 归档或来源摘要无效，或资源名称冲突
     */
    public synchronized boolean registerSnapshot(Path snapshot) throws IOException {
        noLinks(snapshot);
        Path manifest = snapshot.resolve("managed-wheels.json");
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) || Files.size(manifest) > 4 * 1024 * 1024) {
            throw new IOException("发布 Wheel 清单无效");
        }
        JsonNode metadata = mapper.readTree(manifest.toFile());
        if (metadata == null || !metadata.isObject() || !metadata.path("archiveSha256").asText().matches("[a-f0-9]{64}")
                || !metadata.path("imageId").asText().matches("sha256:[a-f0-9]{64}")) {
            throw new IOException("发布 Wheel 清单缺少制品或镜像摘要");
        }
        if (metadata.path("legacy").asBoolean()) return false;
        Path wheels = snapshot.resolve("wheels");
        JsonNode files = metadata.path("files");
        if (!Files.isDirectory(wheels, LinkOption.NOFOLLOW_LINKS) || !files.isArray() || files.size() > 5000
                || !Files.isRegularFile(snapshot.resolve("wheel-requirements.txt"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("发布 Wheel 内容不完整");
        }
        Set<String> names = new HashSet<>();
        for (JsonNode entry : files) {
            String name = entry.path("fileName").asText();
            ProjectResourceStorage.validateName(name);
            Path wheel = wheels.resolve(name);
            if (!names.add(name) || !name.endsWith(".whl") || !Files.isRegularFile(wheel, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(wheel) > MAX_PACKAGE || !ProjectResourceStorage.hash(wheel).equals(entry.path("sha256").asText())) {
                throw new IOException("发布 Wheel 文件或摘要无效：" + name);
            }
        }
        try (java.util.stream.Stream<Path> listed = Files.list(wheels)) {
            if (listed.count() != names.size()) throw new IOException("发布 Wheel 包含清单之外的资源");
        }
        for (JsonNode entry : files) {
            Path wheel = wheels.resolve(entry.path("fileName").asText());
            String origin = entry.path("origin").asText();
            JsonNode sourceHashes = entry.path("sourceHashes");
            if (!sourceHashes.isArray()) throw new IOException("发布 Wheel 来源清单无效");
            List<String> hashes = new ArrayList<>();
            sourceHashes.forEach(value -> hashes.add(value.asText()));
            if ("COLLECTED".equals(origin) && hashes.isEmpty()) {
                store(wheel, wheel.getFileName().toString(), origin);
            } else if ("BUILT".equals(origin) || "CACHE_REBUILT".equals(origin)) {
                ingestDerivedWheel(wheel, hashes, origin);
            } else {
                throw new IOException("发布 Wheel 来源类型无效");
            }
        }
        return true;
    }

    /**
     * 暂停新依赖写入，避免平台目录迁移期间切换仓库或创建新任务。
     * @throws IllegalArgumentException 依赖仓库有活动任务
     */
    public synchronized void beginPlatformMigration() {
        requireIdle();
        platformMigration = true;
    }

    /** 解除平台目录迁移的仓库限制。 */
    public synchronized void endPlatformMigration() { platformMigration = false; }

    /**
     * 查询本次运行中的最近仓库迁移任务。
     * @return 最近任务状态，未迁移时返回空对象
     */
    public synchronized Map<String, Object> relocation() {
        return relocation == null ? Collections.emptyMap() : new LinkedHashMap<>(relocation);
    }

    /**
     * 复制包资源、索引和 uv 缓存，全部复制后原子切换平台使用的仓库目录。
     * @param destination 尚不存在的独立绝对目录
     * @return 后台迁移任务状态
     * @throws IOException 无法创建目标父目录内的暂存目录
     * @throws IllegalArgumentException 目录无效或仓库正被任务使用
     */
    public synchronized Map<String, Object> relocate(String destination) throws IOException {
        requireIdle();
        Path source = root().toRealPath();
        Path target = validateDirectory(destination, false);
        if (!Files.isDirectory(target.getParent()) || !Files.isWritable(target.getParent())
                || Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                || target.startsWith(source) || source.startsWith(target)) {
            throw new IllegalArgumentException("目标须为尚不存在的独立目录，且上级目录已存在并可写");
        }
        Path stage = Files.createTempDirectory(target.getParent(), ".shipyard-dependencies-");
        relocation = new LinkedHashMap<>();
        relocation.put("id", UUID.randomUUID().toString());
        relocation.put("target", target.toString());
        relocation.put("state", "RUNNING");
        relocation.put("message", "正在复制依赖仓库");
        Thread job = new Thread(() -> copyRepository(source, stage, target), "dependency-repository-relocation");
        job.setDaemon(true);
        job.start();
        return relocation();
    }

    private void copyRepository(Path source, Path stage, Path target) {
        try {
            for (String folder : STORAGE_FOLDERS) {
                Path directory = source.resolve(folder);
                noLinks(directory);
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("缺少仓库目录 " + folder);
                copyStorageFolder(directory, source, stage, target, "cache".equals(folder));
            }
            Files.move(stage, target);
            synchronized (this) {
                Settings value = new Settings();
                value.setDirectory(target.toString());
                value.setAutoPull(settings.isAutoPull());
                saveSettings(value);
                finishRelocation("SUCCESS", "依赖仓库已切换到目标目录，源仓库已保留");
            }
        } catch (IOException | RuntimeException ex) {
            finishRelocation("FAILED", "依赖仓库迁移失败：" + ex.getMessage());
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(stage)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) Files.deleteIfExists(path);
            } catch (NoSuchFileException ignored) {
                // A completed copy has already been moved out of staging.
            } catch (IOException ex) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Unable to clean dependency repository staging directory", ex);
            }
        }
    }

    private static void copyStorageFolder(Path directory, Path source, Path stage, Path target, boolean allowLinks) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            /** @param path 当前源目录 @param attrs 源目录属性 @return 遍历状态 @throws IOException 目标目录创建失败 */
            @Override
            public FileVisitResult preVisitDirectory(Path path, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                Files.createDirectory(stage.resolve(source.relativize(path)));
                return FileVisitResult.CONTINUE;
            }

            /** @param path 当前源文件 @param attrs 源文件属性 @return 遍历状态 @throws IOException 目标文件复制失败 */
            @Override
            public FileVisitResult visitFile(Path path, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                Path copy = stage.resolve(source.relativize(path));
                if (attrs.isRegularFile()) {
                    Files.copy(path, copy, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                } else if (allowLinks && attrs.isSymbolicLink()) {
                    Path link = Files.readSymbolicLink(path);
                    if (link.isAbsolute() && link.normalize().startsWith(source)) link = target.resolve(source.relativize(link.normalize()));
                    Files.createSymbolicLink(copy, link);
                } else {
                    throw new IOException("仓库包含不能迁移的文件：" + source.relativize(path));
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private synchronized void finishRelocation(String state, String message) {
        relocation.put("state", state);
        relocation.put("message", message);
    }

    private void requireWritableState() {
        if (platformMigration || (relocation != null && "RUNNING".equals(relocation.get("state")))) {
            throw new IllegalArgumentException("正在迁移工作目录或依赖仓库，请等待任务结束");
        }
    }

    /** 判断是否已显式启用仓库配置。 @return 存在仓库目录设置时为 true */
    public synchronized boolean configured() { return !settings.getDirectory().isEmpty(); }

    /**
     * 为 Python 脚本设置资源路径、联网策略及旧安装路径使用的可选缓存。
     * @param env 项目进程环境，仅在已配置仓库时修改
     * @throws IllegalArgumentException 仓库目录不可用
     */
    public synchronized void applyEnvironment(Map<String, String> env) {
        requireWritableState();
        if (!configured()) return;
        Path root = root();
        Path packages = resources();
        Path cache = root.resolve("cache");
        if (Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)) {
            env.put("UV_CACHE_DIR", cache.toString());
        } else {
            env.remove("UV_CACHE_DIR");
        }
        env.put("SHIPYARD_DEPENDENCY_RESOURCES", packages.toString());
        env.put("PYTHON_ONLINE", Boolean.toString(settings.isAutoPull()));
    }

    /**
     * 查询按包名、版本和文件名排列的已入库资源；不执行任何 Python 代码。
     * @return 包版本、平台标签、大小和 SHA-256
     * @throws IOException 索引不可读
     */
    public synchronized List<PackageInfo> packages() throws IOException {
        if (!configured()) return Collections.emptyList();
        Path index = root().resolve("index"); noLinks(index);
        if (!Files.isDirectory(index)) throw new IllegalArgumentException("仓库索引目录不可用，请重新保存设置");
        List<Path> entries;
        try (java.util.stream.Stream<Path> files = Files.list(index)) { entries = files.filter(p -> p.getFileName().toString().matches("[a-f0-9]{64}\\.json")).limit(5001).collect(Collectors.toList()); }
        if (entries.size() > 5000) throw new IllegalArgumentException("仓库资源超过5000项，请清理后重试");
        List<PackageInfo> result = new ArrayList<>();
        for (Path entry : entries) {
            PackageInfo value = read(entry.getFileName().toString().substring(0, 64)); Path file = resources().resolve(value.getFileName()); noLinks(file);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == value.getSize()) result.add(value);
        }
        result.sort(Comparator.comparing(PackageInfo::getName).thenComparing(PackageInfo::getVersion).thenComparing(PackageInfo::getFileName)); return result;
    }

    /**
     * 校验上传归档后按内容摘要入库；同名异内容资源不可覆盖。
     * @param upload 单个 wheel 或源码包
     * @return 已保存的依赖资源元数据
     * @throws IOException 文件复制或索引写入失败
     * @throws IllegalArgumentException 包格式、文件名、大小无效或同名内容冲突
     */
    public synchronized PackageInfo upload(MultipartFile upload) throws IOException {
        requireWritableState();
        if (upload == null || upload.isEmpty() || upload.getSize() > MAX_PACKAGE) throw new IllegalArgumentException("依赖包须为1至500 MiB文件");
        String name = upload.getOriginalFilename(); ProjectResourceStorage.validateName(name);
        Path temporary = Files.createTempFile(resources(), ".upload-", ".tmp");
        try {
            try (InputStream in = upload.getInputStream(); OutputStream out = Files.newOutputStream(temporary)) { ProjectResourceStorage.copy(in, out, MAX_PACKAGE); }
            return store(temporary, name, "UPLOAD");
        } finally { Files.deleteIfExists(temporary); }
    }

    /**
     * 将导出任务校验过的分发包收录，保留仓库中已存在的同名不同摘要资源。
     * @param directory 本次收集任务的分发包目录
     * @param recoveredNames 已按缓存来源清单处理的文件名
     * @return 因同名不同摘要而跳过的文件名
     * @throws IOException 包或索引读取失败
     * @throws IllegalArgumentException 包归档、文件名或仓库路径无效
     */
    public synchronized List<String> ingestForExport(Path directory, Set<String> recoveredNames) throws IOException {
        if (!configured() || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return Collections.emptyList();
        noLinks(directory);
        List<Path> files;
        try (java.util.stream.Stream<Path> stream = Files.list(directory)) {
            files = stream.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).collect(Collectors.toList());
        }
        List<String> conflicts = new ArrayList<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            if (recoveredNames.contains(name) || !(name.endsWith(".whl") || name.endsWith(".tar.gz") || name.endsWith(".zip"))
                    || Files.size(file) > MAX_PACKAGE) continue;
            try { store(file, name, "COLLECTED"); }
            catch (PackageNameConflictException ex) { conflicts.add(name); }
        }
        return conflicts;
    }

    /**
     * 将来源摘要和 RECORD 已校验的缓存 Wheel 入库，并保存独立的锁文件摘要映射。
     * @param source 迁移任务生成的标准 Wheel
     * @param sourceHashes uv 缓存记录的原始分发包摘要
     * @return 带缓存来源信息的受管资源
     * @throws IOException 入库或来源映射保存失败
     * @throws IllegalArgumentException 原始摘要为空、格式不合法或存在同名冲突
     */
    public synchronized PackageInfo ingestCache(Path source, List<String> sourceHashes) throws IOException {
        return ingestDerivedWheel(source, sourceHashes, "CACHE_REBUILT");
    }

    /**
     * 保存导出补齐阶段构建的 Wheel 和已经通过锁文件校验的源码分发包摘要。
     * @param source 在目标镜像内构建的 Wheel
     * @param sourceHashes 本次用于构建的源码包摘要
     * @return 入库资源元数据
     * @throws IOException 入库或来源记录失败
     * @throws IllegalArgumentException 来源摘要无效或存在同名不同摘要资源
     */
    public synchronized PackageInfo ingestBuiltWheel(Path source, List<String> sourceHashes) throws IOException {
        return ingestDerivedWheel(source, sourceHashes, "BUILT");
    }

    private PackageInfo ingestDerivedWheel(Path source, List<String> sourceHashes, String origin) throws IOException {
        if (sourceHashes == null || sourceHashes.isEmpty() || sourceHashes.size() > 100
                || sourceHashes.stream().anyMatch(hash -> hash == null || !hash.matches("[a-f0-9]{64}")))
            throw new IllegalArgumentException("缓存来源摘要无效");
        Path provenance = resources().resolve(".shipyard-cache"); noLinks(provenance); Files.createDirectories(provenance);
        PackageInfo info = store(source, source.getFileName().toString(), origin);
        Set<String> hashes = new TreeSet<>(sourceHashes);
        if (info.getSourceHashes() != null) hashes.addAll(info.getSourceHashes());
        info.setSourceHashes(new ArrayList<>(hashes)); info.setOrigin(origin);
        Path mapping = provenance.resolve(info.getId() + ".json"); noLinks(mapping);
        Path temporary = Files.createTempFile(provenance, ".migration-", ".tmp");
        try { mapper.writeValue(temporary.toFile(), info); replace(temporary, mapping); }
        finally { Files.deleteIfExists(temporary); }
        Path index = root().resolve("index").resolve(info.getId() + ".json"); noLinks(index);
        temporary = Files.createTempFile(index.getParent(), ".migration-", ".tmp");
        try { mapper.writeValue(temporary.toFile(), info); replace(temporary, index); }
        finally { Files.deleteIfExists(temporary); }
        return info;
    }

    /**
     * 下载时重新核对实际摘要，避免分发被外部修改的资源。
     * @param id 内容 SHA-256
     * @return 已校验的资源文件
     * @throws IOException 无法读取文件
     * @throws IllegalArgumentException 资源不存在或摘要不符
     */
    public synchronized Path download(String id) throws IOException {
        PackageInfo info = read(id); Path file = resources().resolve(info.getFileName()); noLinks(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !id.equals(ProjectResourceStorage.hash(file))) throw new IllegalArgumentException("依赖资源缺失或摘要已改变，请重新上传"); return file;
    }

    /**
     * 删除指定资源及索引，不修改已部署项目的独立环境。
     * @param id 内容 SHA-256
     * @throws IOException 文件删除失败
     * @throws IllegalArgumentException 存在仓库任务或资源不存在
     */
    public synchronized void delete(String id) throws IOException {
        requireIdle(); PackageInfo info = read(id); Path file = resources().resolve(info.getFileName()); noLinks(file);
        Path mapping = resources().resolve(".shipyard-cache").resolve(id + ".json"); noLinks(mapping);
        Files.deleteIfExists(mapping); Files.deleteIfExists(file); Files.deleteIfExists(root().resolve("index").resolve(id + ".json"));
    }

    /** 持有任务期间的目录和策略快照，阻止删除资源或切换目录。 @return 可释放的租约，未配置时为空 */
    public synchronized Lease acquire() {
        return acquire(false);
    }

    /**
     * 串行收集和入库，避免并发任务为同一个锁定源码各自构建 Wheel。
     * @return 须由调用线程释放的租约，未配置仓库时为空
     * @throws IllegalArgumentException 仓库目录不可用
     * @throws IllegalStateException 等待收集时被中断
     */
    public Lease acquireForWheelCollection() {
        try {
            wheelCollection.lockInterruptibly();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Wheel 收集时被中断", error);
        }
        Lease lease = null;
        try {
            lease = acquire(true);
            return lease;
        } finally {
            if (lease == null) wheelCollection.unlock();
        }
    }

    private synchronized Lease acquire(boolean exclusive) {
        requireWritableState();
        if (!configured()) return null;
        Path resources = resources();
        readers++;
        return new Lease(resources, resources.getParent().resolve("cache"), settings.isAutoPull(), exclusive);
    }

    private PackageInfo store(Path source, String name, String origin) throws IOException {
        requireWritableState();
        Map<String, String> metadata;
        try { metadata = PythonPackageArchive.inspect(source, name); }
        catch (IOException ex) { throw new IllegalArgumentException("依赖归档格式损坏或无法读取，请检查文件内容", ex); }
        String sha = ProjectResourceStorage.hash(source); Path index = root().resolve("index").resolve(sha + ".json"); noLinks(index);
        if (Files.exists(index)) { PackageInfo previous = read(sha); download(sha); return previous; }
        if (packages().size() >= 5000) throw new IllegalArgumentException("仓库最多保存5000个资源");
        Path target = resources().resolve(name); noLinks(target);
        if (Files.exists(target) && !sha.equals(ProjectResourceStorage.hash(target))) throw new PackageNameConflictException(name);
        PackageInfo info = new PackageInfo(); info.setId(sha); info.setSha256(sha); info.setFileName(name); info.setSize(Files.size(source));
        info.setName(metadata.get("name")); info.setVersion(metadata.get("version")); info.setType(metadata.get("type")); info.setTags(metadata.get("tags")); info.setOrigin(origin); info.setUploadedAt(Instant.now().toString());
        boolean created = !Files.exists(target);
        if (created) {
            Path staged = Files.createTempFile(target.getParent(), ".incoming-", ".tmp");
            try { Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING); Files.move(staged, target); }
            finally { Files.deleteIfExists(staged); }
        }
        Path temporary = Files.createTempFile(index.getParent(), "index-", ".tmp");
        try { mapper.writeValue(temporary.toFile(), info); replace(temporary, index); }
        catch (IOException | RuntimeException ex) { if (created) Files.deleteIfExists(target); throw ex; }
        finally { Files.deleteIfExists(temporary); }
        return info;
    }
    static final class PackageNameConflictException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private PackageNameConflictException(String name) {
            super("同名依赖包内容不同，禁止覆盖：" + name);
        }
    }

    private PackageInfo read(String id) throws IOException {
        if (id == null || !id.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("依赖资源标识无效");
        Path index = root().resolve("index").resolve(id + ".json"); noLinks(index);
        if (!Files.isRegularFile(index) || Files.size(index) > 65536) throw new IllegalArgumentException("依赖资源不存在");
        PackageInfo info = mapper.readValue(index.toFile(), PackageInfo.class); ProjectResourceStorage.validateName(info.getFileName());
        if (!id.equals(info.getId()) || !id.equals(info.getSha256()) || info.getName() == null || info.getVersion() == null || info.getSize() <= 0) throw new IOException("依赖仓库索引损坏"); return info;
    }
    private Path root() { if (!configured()) throw new IllegalArgumentException("请先配置依赖仓库存储目录"); return validateDirectory(settings.getDirectory(), true); }
    private Path resources() { Path dir = root().resolve("packages"); noLinks(dir); if (!Files.isDirectory(dir)) throw new IllegalArgumentException("依赖资源目录不可用，请重新保存设置"); return dir; }
    private void requireIdle() { requireWritableState(); if (readers > 0) throw new IllegalArgumentException("仓库正在被依赖任务使用，请任务结束后再修改设置或删除资源"); }
    private static Path validateDirectory(String value, boolean exists) {
        if (value == null || value.trim().isEmpty() || value.contains(",") || value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("请选择已有的服务器绝对目录，路径不能包含逗号或控制字符");
        Path dir = Paths.get(value).normalize();
        if (!dir.isAbsolute() || dir.getParent() == null) throw new IllegalArgumentException("依赖仓库必须是非根目录的绝对路径"); noLinks(dir);
        if (exists && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("依赖仓库目录不存在或不可访问"); return dir;
    }
    private static void noLinks(Path path) { for (Path p = path; p != null; p = p.getParent()) if (Files.isSymbolicLink(p)) throw new IllegalArgumentException("依赖仓库路径不得包含符号链接"); }
    private static long directoryBytes(Path path) throws IOException {
        noLinks(path); if (!Files.isDirectory(path)) return 0;
        try (java.util.stream.Stream<Path> files = Files.walk(path)) { return files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).mapToLong(p -> { try { return Files.size(p); } catch (IOException e) { return 0; } }).sum(); }
    }
    private static void replace(Path source, Path target) throws IOException { try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); } catch (AtomicMoveNotSupportedException ex) { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING); } }

    /** @author xiesong @date 2026-11-19 @description 仓库目录与容器联网策略 */
    @Data
    public static class Settings { private String directory = ""; private boolean autoPull; }
    /** @author xiesong @date 2026-11-19 @description 不含执行代码的依赖包索引 */
    @Data
    public static class PackageInfo { private String id, sha256, fileName, name, version, type, tags, origin, uploadedAt; private long size; private List<String> sourceHashes = new ArrayList<>(); }
    /** @author xiesong @date 2026-11-19 @description 仓库任务持有的不可变路径和联网策略 */
    public final class Lease implements AutoCloseable {
        public final Path resources, cache;
        public final boolean autoPull;
        private final boolean exclusive;
        private boolean closed;

        private Lease(Path resources, Path cache, boolean autoPull, boolean exclusive) {
            this.resources = resources;
            this.cache = cache;
            this.autoPull = autoPull;
            this.exclusive = exclusive;
        }

        /**
         * 释放目录保护和独占收集权限。重复释放无副作用。
         * @throws IllegalMonitorStateException 独占租约由其他线程释放
         */
        @Override public void close() {
            synchronized (PythonDependencyRepository.this) {
                if (closed) return;
                if (exclusive) wheelCollection.unlock();
                closed = true;
                readers--;
            }
        }
    }
}
