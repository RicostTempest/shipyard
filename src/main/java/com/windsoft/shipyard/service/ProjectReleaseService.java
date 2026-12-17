package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.ArtifactBuildSource;

import com.fasterxml.jackson.databind.*;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.Parameter;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.ProjectProfile;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.*;
import com.windsoft.shipyard.entity.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.*;
import javax.annotation.PreDestroy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 服务版本制品打包、受限ZIP导入及保留本机参数的事务合并
 */
@Service
public class ProjectReleaseService {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ProjectReleaseService.class);
    private static final long MAX_ARCHIVE=500L*1024*1024, MAX_EXPANDED=1024L*1024*1024;
    private static final String DOCKER_IMAGE_NAME = "docker-image.tar";
    private static final String DOCKER_IMAGE_ENTRY = "images/" + DOCKER_IMAGE_NAME;
    private static final int MAX_ENTRIES=1000, MAX_JSON=2*1024*1024;
    private static final long REVIEW_LIFETIME_MILLIS = 30 * 60 * 1000L;
    private static final int MAX_PENDING_REVIEWS = 4;
    private static final int MAX_REVIEW_TICKETS = 64;
    private final DeployConfigService configs;
    private final UploadedFileService artifacts;
    private final ProjectReleaseRecordService releases;
    private final ProjectConsoleService console;
    private final ProjectSqlRepositoryService scripts;
    private final ProjectResourceStorage storage;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;
    private final DockerImageService dockerImages;
    private final CenterCapabilities center;
    private final Map<String, PendingImport> pendingImports = new LinkedHashMap<>();

    private static final class PreparedImport {
        final Path stage, archive;
        final Manifest manifest;
        final JsonNode project;
        final Map<String, Path> entries;
        final String archiveHash;

        PreparedImport(Path stage, Path archive, Manifest manifest, JsonNode project,
                Map<String, Path> entries, String archiveHash) {
            this.stage = stage;
            this.archive = archive;
            this.manifest = manifest;
            this.project = project;
            this.entries = entries;
            this.archiveHash = archiveHash;
        }
    }

    private static final class PendingImport {
        final String sessionId;
        final ImportPreview preview;
        long expiresAt = System.currentTimeMillis() + REVIEW_LIFETIME_MILLIS;
        PreparedImport prepared;
        ImportResult result;

        PendingImport(String sessionId, ImportPreview preview, PreparedImport prepared) {
            this.sessionId = sessionId;
            this.preview = preview;
            this.prepared = prepared;
        }
    }

    /**
     * 创建版本服务，不依赖部署器或服务启动器。
     * @param configs 服务配置
     * @param artifacts 已上传资源
     * @param releases 版本元数据
     * @param console 参数配置
     * @param scripts 服务 SQL 仓库
     * @param storage 服务器资源
     * @param mapper JSON 转换
     * @param transaction 平台数据库事务
     * @param dockerImages 本机镜像归档操作
     * @param center 镜像操作权限
     */
    public ProjectReleaseService(DeployConfigService configs,UploadedFileService artifacts,ProjectReleaseRecordService releases,
            ProjectConsoleService console,ProjectSqlRepositoryService scripts,ProjectResourceStorage storage,
            ObjectMapper mapper, TransactionTemplate transaction, DockerImageService dockerImages, CenterCapabilities center) {
        this.configs=configs; this.artifacts=artifacts; this.releases=releases; this.console=console;
        this.scripts=scripts; this.storage=storage; this.mapper=mapper; this.transaction=transaction;
        this.dockerImages = dockerImages;
        this.center = center;
    }

    /**
     * 创建版本 ZIP，包含服务配置、所选资源或当前 Docker 镜像以及仓库 SQL，不携带执行历史。
     * @param configId 所属服务
     * @param input 版本号和资源主键
     * @return 可下载版本记录
     * @throws IOException 文件不可读或打包失败
     */
    public synchronized ProjectRelease create(Long configId,ReleaseInput input) throws IOException {
        DeployConfig config=configs.requireConfig(configId);
        if (input==null || input.getVersion()==null || !input.getVersion().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))
            throw new IllegalArgumentException("版本号须为 1 至 64 位字母、数字、点、下划线或短横线");
        List<Long> artifactIds = input.getArtifactIds() == null ? Collections.emptyList() : input.getArtifactIds();
        boolean includeImage = isDocker(config.getDeployType()) && artifactIds.isEmpty();
        if (includeImage) {
            requireImageAccess();
        } else if (artifactIds.isEmpty() || artifactIds.size() > 100 || new HashSet<>(artifactIds).size() != artifactIds.size()) {
            throw new IllegalArgumentException("请选择 1 至 100 个不重复的本服务资源包");
        }
        if (releases.lambdaQuery().eq(ProjectRelease::getConfigId,configId).eq(ProjectRelease::getVersion,input.getVersion()).count()>0)
            throw new IllegalArgumentException("当前服务版本号已存在");
        Path stage = includeImage ? storage.staging() : null;
        try {
            return writeRelease(config, input.getVersion(), artifactIds, stage);
        } finally {
            if (stage != null) cleanupStage(stage);
        }
    }

    private ProjectRelease writeRelease(DeployConfig config, String version, List<Long> artifactIds, Path stage) throws IOException {
        Long configId = config.getId();
        Manifest manifest=new Manifest(); manifest.setCode(config.getCode()); manifest.setReleaseVersion(version);
        byte[] project=mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(console.export(configId));
        manifest.setProjectSha256(hashBytes(project));
        Map<String,Path> files=new LinkedHashMap<>(); int index=0;
        for (Long id:artifactIds) {
            UploadedFile record=artifacts.getFileById(id).orElseThrow(()->new IllegalArgumentException("资源不存在"));
            if (!configId.equals(record.getConfigId()) || UploadedFile.FileStatus.isDeleted(record.getStatus())) throw new IllegalArgumentException("资源不属于当前服务或已删除");
            ProjectResourceStorage.validateName(record.getName()); Path file=artifactPath(record);
            String entry="resources/"+(index++)+"/"+record.getName();
            BundleFile resource = bundle(record.getName(), entry, file);
            resource.setGitBranch(record.getGitBranch());
            resource.setGitCommit(record.getGitCommit());
            resource.setBuildSource(record.getBuildSource());
            manifest.getArtifacts().add(resource);
            files.put(entry,file);
        }
        if (stage != null) {
            Path archive = stage.resolve(DOCKER_IMAGE_NAME);
            String reference = DockerRunCommand.parse(config.getCommand()).getImage();
            dockerImages.saveForProject(reference, archive);
            if (Files.size(archive) > MAX_ARCHIVE) {
                throw new IllegalArgumentException("该镜像超过版本包单文件限制（500 MiB），请直接传输镜像归档");
            }
            dockerImages.validateProjectArchive(reference, archive);
            manifest.setDockerImage(bundle(DOCKER_IMAGE_NAME, DOCKER_IMAGE_ENTRY, archive));
            files.put(DOCKER_IMAGE_ENTRY, archive);
        }
        for (ProjectSqlScript record:scripts.all(configId)) {
            Path file=scripts.path(configId,record.getId()); String entry="sql/"+record.getFileName();
            manifest.getScripts().add(bundle(record.getFileName(),entry,file)); files.put(entry,file);
        }
        if (files.size()+2>MAX_ENTRIES) throw new IllegalArgumentException("版本包含文件过多，请精简资源和脚本");
        long total=project.length; for (BundleFile f:manifest.getArtifacts()) total+=f.getSize(); for (BundleFile f:manifest.getScripts()) total+=f.getSize();
        if (manifest.getDockerImage() != null) total += manifest.getDockerImage().getSize();
        if (total>MAX_EXPANDED) throw new IllegalArgumentException("版本内容超过 1 GiB，请拆分资源包");
        String name=config.getCode()+"-"+version+"-"+UUID.randomUUID().toString().substring(0,8)+".zip";
        Path target=storage.file("artifact",config.getCode(),name); Path temp=Files.createTempFile(target.getParent(),".release-",".tmp");
        try {
            try (ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(temp),StandardCharsets.UTF_8)) {
                write(out,"project.json",project);
                for (Map.Entry<String,Path> entry:files.entrySet()) {
                    out.putNextEntry(new ZipEntry(entry.getKey()));
                    try (InputStream in=Files.newInputStream(entry.getValue())) { ProjectResourceStorage.copy(in,out,MAX_ARCHIVE); }
                    out.closeEntry();
                }
                // Ensure manifest hashes describe the bytes packaged, even if legacy resources changed externally.
                for (BundleFile entry:manifest.getArtifacts()) verifyFile(files.get(entry.getEntry()),entry);
                for (BundleFile entry:manifest.getScripts()) verifyFile(files.get(entry.getEntry()),entry);
                if (manifest.getDockerImage() != null) verifyFile(files.get(DOCKER_IMAGE_ENTRY), manifest.getDockerImage());
                write(out,"manifest.json",mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest));
            }
            if (Files.size(temp)>MAX_ARCHIVE) throw new IllegalArgumentException("版本 ZIP 超过 500 MiB，请拆分");
            ProjectRelease release=new ProjectRelease(); release.setConfigId(configId); release.setVersion(version); release.setFileName(name);
            release.setSize(Files.size(temp)); release.setSha256(ProjectResourceStorage.hash(temp)); release.setCreateTime(LocalDateTime.now()); release.setUpdateTime(LocalDateTime.now());
            Files.move(temp,target);
            try { if (!releases.save(release)) throw new IllegalStateException("版本元数据保存失败"); }
            catch (RuntimeException e) { Files.deleteIfExists(target); throw e; }
            return release;
        } finally { Files.deleteIfExists(temp); }
    }

    /**
     * 列出服务版本制品，包含实际文件名及下载所需主键。
     * @param configId 服务主键
     * @return 按创建顺序倒序排列的版本
     */
    public List<ProjectRelease> list(Long configId) {
        configs.requireConfig(configId);
        return releases.lambdaQuery().eq(ProjectRelease::getConfigId,configId).orderByDesc(ProjectRelease::getId).list();
    }

    /**
     * 校验服务归属和文件内容后返回版本下载路径。
     * @param configId 服务主键
     * @param releaseId 版本主键
     * @return 实际ZIP
     * @throws IOException 文件不存在或摘要异常
     */
    public Path download(Long configId,Long releaseId) throws IOException {
        DeployConfig config=configs.requireConfig(configId); ProjectRelease release=releases.getById(releaseId);
        if (release==null || !configId.equals(release.getConfigId())) throw new IllegalArgumentException("版本不存在于当前服务");
        Path file=storage.file("artifact",config.getCode(),release.getFileName());
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || !release.getSha256().equals(ProjectResourceStorage.hash(file)))
            throw new IllegalArgumentException("版本文件缺失或已被修改，请核查服务器资源");
        return file;
    }

    /**
     * 删除当前服务的版本记录与 ZIP，保留原始部署资源、SQL 和发布历史。
     * @param configId 所属服务主键
     * @param releaseId 待删除版本主键
     * @throws IOException 文件暂存或恢复失败
     * @throws IllegalArgumentException 版本不属于当前服务或文件路径不安全
     * @throws IllegalStateException 版本记录删除失败
     */
    public synchronized void delete(Long configId,Long releaseId) throws IOException {
        DeployConfig config=configs.requireConfig(configId);
        ProjectRelease release=releases.getById(releaseId);
        if (release==null || !configId.equals(release.getConfigId())) throw new IllegalArgumentException("版本不存在于当前服务");
        Path file=storage.file("artifact",config.getCode(),release.getFileName());
        Path backup=null;
        if (Files.exists(file,LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("版本文件不是普通文件，请核查服务器资源");
            backup=file.resolveSibling(".deleted-release-"+UUID.randomUUID()+".tmp");
            Files.move(file,backup);
        }
        try {
            transaction.execute(status -> {
                if (!releases.removeById(releaseId)) throw new IllegalStateException("版本记录删除失败，请刷新后重试");
                return null;
            });
        } catch (RuntimeException failure) {
            if (backup!=null) {
                try { Files.move(backup,file); }
                catch (IOException restoreFailure) { failure.addSuppressed(restoreFailure); }
            }
            throw failure;
        }
        if (backup!=null) {
            try { Files.deleteIfExists(backup); }
            catch (IOException cleanupFailure) { LOG.warn("版本记录已删除，暂存文件清理失败：{}",backup,cleanupFailure); }
        }
    }

    /**
     * 导入服务 JSON 或本平台 ZIP；同名 SQL 以包内内容覆盖，失败恢复原文件，不执行 SQL，不部署，不启动。
     * @param file JSON/ZIP 上传
     * @return 新增资源与脚本数量、服务合并状态及全托管路径迁移记录
     * @throws IOException 上传、ZIP或文件校验失败
     */
    public synchronized ImportResult importFile(MultipartFile file) throws IOException {
        String name = validateUpload(file);
        Path stage = storage.staging();
        try {
            PreparedImport prepared = prepare(file, name, stage);
            return apply(prepared, false, Collections.emptyMap());
        } finally {
            cleanupStage(stage);
        }
    }

    /**
     * 使用服务 JSON 新建服务，已有同编码配置时拒绝覆盖。
     * @param file 服务 JSON
     * @return 已创建的服务及路径调整信息
     * @throws IOException JSON 不可读
     * @throws IllegalArgumentException 文件格式不支持或服务编码已经存在
     */
    public synchronized ImportResult createFromJson(MultipartFile file) throws IOException {
        String name = validateUpload(file);
        if (!name.toLowerCase(Locale.ROOT).endsWith(".json")) throw new IllegalArgumentException("请选择服务配置 JSON");
        PreparedImport prepared = prepare(file, name, null);
        String code = prepared.project.path("code").asText();
        if (configs.getConfigByCode(code).isPresent()) throw new IllegalArgumentException("服务编码已存在，请使用新的服务编码");
        return apply(prepared, false, Collections.emptyMap());
    }

    /**
     * 校验并暂存发布 ZIP，返回目标工作目录、新参数及包内脚本差异。
     * @param file 版本 ZIP
     * @param sessionId 当前浏览器会话
     * @return 绑定当前会话的发布预览和确认凭证
     * @throws IOException 上传读取或暂存失败
     * @throws IllegalArgumentException 包格式、目标设置或待确认数量无效
     */
    public synchronized ImportPreview previewImport(MultipartFile file, String sessionId) throws IOException {
        String name = validateUpload(file);
        if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) throw new IllegalArgumentException("请选择版本 ZIP");
        expireImports();
        long active = pendingImports.values().stream().filter(value -> value.prepared != null).count();
        if (active >= MAX_PENDING_REVIEWS) throw new IllegalArgumentException("待确认的发布过多，请关闭不用的发布弹窗后重试");
        if (pendingImports.size() >= MAX_REVIEW_TICKETS) {
            String oldest = pendingImports.entrySet().stream().filter(entry -> entry.getValue().result != null)
                    .map(Map.Entry::getKey).findFirst().orElseThrow(IllegalStateException::new);
            pendingImports.remove(oldest);
        }
        Path stage = storage.staging();
        boolean retained = false;
        try {
            PreparedImport prepared = prepare(file, name, stage);
            String ticket = UUID.randomUUID().toString();
            ImportPreview preview = buildPreview(prepared, ticket);
            pendingImports.put(ticket, new PendingImport(sessionId, preview, prepared));
            retained = true;
            return preview;
        } finally {
            if (!retained) cleanupStage(stage);
        }
    }

    /**
     * 读取已校验的包内 SQL 正文供确认。
     * @param ticket 发布预览凭证
     * @param sessionId 当前浏览器会话
     * @param name 清单内的 SQL 文件名
     * @return UTF-8 脚本正文
     * @throws IOException 无法读取暂存文件
     * @throws IllegalArgumentException 预览已失效或脚本不在清单中
     */
    public synchronized String previewImportScript(String ticket, String sessionId, String name) throws IOException {
        PreparedImport prepared = requirePreview(ticket, sessionId).prepared;
        if (prepared == null) throw new IllegalArgumentException("此版本已发布，请从脚本仓库查看正文");
        BundleFile entry = prepared.manifest.getScripts().stream().filter(script -> script.getName().equals(name))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("发布包中没有此脚本"));
        return new String(Files.readAllBytes(prepared.entries.get(entry.getEntry())), StandardCharsets.UTF_8);
    }

    /**
     * 按已确认的预览登记配置及制品。重复提交同一凭证返回同一结果。
     * @param ticket 发布预览凭证
     * @param sessionId 当前浏览器会话
     * @param confirmation 新参数的服务值
     * @return 已发布服务、资源和包内脚本的登记结果
     * @throws IOException 文件不可读或写入失败
     * @throws IllegalArgumentException 预览已失效、目标已变化或参数值无效
     */
    public synchronized ImportResult confirmImport(String ticket, String sessionId, ImportConfirmation confirmation) throws IOException {
        PendingImport pending = requirePreview(ticket, sessionId);
        if (pending.result != null) return pending.result;
        Map<String, String> values = confirmation.getParameterValues();
        Set<String> editable = new HashSet<>();
        pending.preview.getParameters().forEach(parameter -> editable.add(parameter.getName()));
        if (values == null || !editable.containsAll(values.keySet())) throw new IllegalArgumentException("只能填写本次发布确认的参数");
        synchronized (console) {
            if (!pending.preview.equals(buildPreview(pending.prepared, ticket))) {
                throw new IllegalArgumentException("发布目标配置已变化，请重新上传并确认");
            }
            pending.result = apply(pending.prepared, true, values);
        }
        cleanupStage(pending.prepared.stage);
        pending.prepared = null;
        pending.expiresAt = System.currentTimeMillis() + REVIEW_LIFETIME_MILLIS;
        return pending.result;
    }

    /**
     * 释放当前会话放弃的发布预览文件。
     * @param ticket 发布预览凭证
     * @param sessionId 当前浏览器会话
     */
    public synchronized void discardImport(String ticket, String sessionId) {
        PendingImport pending = pendingImports.get(ticket);
        if (pending != null && pending.sessionId.equals(sessionId) && pending.prepared != null) {
            pendingImports.remove(ticket);
            cleanupStage(pending.prepared.stage);
        }
    }

    /** 定期回收过期预览和已确认的重试凭证。 */
    @Scheduled(fixedDelay = 60000)
    public synchronized void expireImports() {
        long now = System.currentTimeMillis();
        pendingImports.values().removeIf(pending -> {
            if (pending.expiresAt > now) return false;
            if (pending.prepared != null) cleanupStage(pending.prepared.stage);
            return true;
        });
    }

    /** 关闭应用时释放仍待确认的临时发布文件。 */
    @PreDestroy
    public synchronized void closeImportPreviews() {
        pendingImports.values().forEach(pending -> {
            if (pending.prepared != null) cleanupStage(pending.prepared.stage);
        });
        pendingImports.clear();
    }

    private PendingImport requirePreview(String ticket, String sessionId) {
        expireImports();
        PendingImport pending = pendingImports.get(ticket);
        if (pending == null || !pending.sessionId.equals(sessionId))
            throw new IllegalArgumentException("发布预览已失效，请重新上传文件");
        return pending;
    }

    private boolean isDocker(String deployType) {
        return DeployConfig.DeployType.DOCKER_COMMAND.getCode().equals(deployType);
    }

    private String dockerReference(JsonNode project) {
        return DockerRunCommand.parse(project.path("command").asText()).getImage();
    }

    private void requireImageAccess() {
        if (!center.hasFullAccess()) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "请在环境准备中解锁 Docker 镜像导入及导出功能");
        }
    }

    private static String validateUpload(MultipartFile file) {
        String name = file.getOriginalFilename();
        ProjectResourceStorage.validateName(name);
        if (file.isEmpty() || file.getSize() > MAX_ARCHIVE) throw new IllegalArgumentException("上传文件为空或超过 500 MiB");
        return name;
    }

    private PreparedImport prepare(MultipartFile file, String name, Path stage) throws IOException {
        String lower=name.toLowerCase(Locale.ROOT);
        try {
            if (lower.endsWith(".json")) {
                if (file.getSize()>MAX_JSON) throw new IllegalArgumentException("服务配置 JSON 超过 2 MiB");
                return new PreparedImport(stage, null, null, readProject(file.getInputStream()), Collections.emptyMap(), null);
            }
            if (!lower.endsWith(".zip")) throw new IllegalArgumentException("仅支持服务配置 JSON 或版本 ZIP");
            Path uploaded=stage.resolve("uploaded.zip");
            try (InputStream in=file.getInputStream(); OutputStream out=Files.newOutputStream(uploaded,StandardOpenOption.CREATE_NEW)) {
                ProjectResourceStorage.copy(in,out,MAX_ARCHIVE);
            }
            Map<String,Path> entries=unzip(new PathUpload(uploaded,name),stage);
            if (!entries.containsKey("manifest.json") || !entries.containsKey("project.json")) throw new IllegalArgumentException("不是 Shipyard 版本包，缺少 manifest.json 或 project.json");
            if (Files.size(entries.get("manifest.json"))>MAX_JSON || Files.size(entries.get("project.json"))>MAX_JSON) throw new IllegalArgumentException("版本清单或服务配置 JSON 过大");
            JsonNode manifestJson=mapper.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(Files.readAllBytes(entries.get("manifest.json")));
            if (!manifestJson.isObject() || !"shipyard-release".equals(manifestJson.path("format").asText())
                    || manifestJson.path("version").asInt()!=1) throw new IllegalArgumentException("缺少受支持的版本格式标识");
            Manifest manifest=mapper.treeToValue(manifestJson,Manifest.class);
            if (!"shipyard-release".equals(manifest.getFormat()) || manifest.getVersion()!=1 || manifest.getArtifacts()==null || manifest.getScripts()==null
                    || manifest.getArtifacts().size()>100 || manifest.getReleaseVersion()==null
                    || !manifest.getReleaseVersion().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) throw new IllegalArgumentException("版本清单格式或版本无效");
            JsonNode dependencyMetadata=manifest.getDependencies();
            if (dependencyMetadata!=null && !dependencyMetadata.isNull()) {
                String dependencyMode=dependencyMetadata.path("mode").asText();
                if (!dependencyMetadata.isObject() || !Arrays.asList("FULL","DELTA").contains(dependencyMode)
                        || !manifest.getReleaseVersion().equals(dependencyMetadata.path("targetVersion").asText())
                        || !dependencyMetadata.path("lockSha256").asText().matches("[0-9a-f]{64}")
                        || !dependencyMetadata.path("runtime").isObject()
                        || ("DELTA".equals(dependencyMode) && (!dependencyMetadata.path("baseLockSha256").asText().matches("[0-9a-f]{64}")
                            || !dependencyMetadata.path("baseVersion").asText().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))))
                    throw new IllegalArgumentException("依赖清单、运行环境或增量前置版本信息无效");
            }
            if (!ProjectResourceStorage.hash(entries.get("project.json")).equals(manifest.getProjectSha256())) throw new IllegalArgumentException("服务配置 JSON 摘要不匹配");
            JsonNode project=readProject(Files.newInputStream(entries.get("project.json")));
            if (!project.path("code").asText().equals(manifest.getCode())) throw new IllegalArgumentException("清单与服务编码不一致");
            Set<String> expected=new HashSet<>(Arrays.asList("project.json","manifest.json")); Set<String> sqlNames=new HashSet<>();
            for (BundleFile entry : manifest.getArtifacts()) {
                checkEntry(entries, expected, entry, "resources/");
                ArtifactBuildSource.apply(new UploadedFile(), entry.getGitBranch(), entry.getGitCommit(), entry.getBuildSource());
            }
            BundleFile image = manifest.getDockerImage();
            if (image != null) {
                requireImageAccess();
                if (!isDocker(project.path("compatibilityDeployType").asText()) || !DOCKER_IMAGE_ENTRY.equals(image.getEntry())
                        || !manifest.getArtifacts().isEmpty()
                        || (dependencyMetadata != null && !dependencyMetadata.isNull())) {
                    throw new IllegalArgumentException("Docker 项目 ZIP 须包含一个镜像归档");
                }
                checkEntry(entries, expected, image, "images/");
                dockerImages.validateProjectArchive(dockerReference(project), entries.get(DOCKER_IMAGE_ENTRY));
            }
            for (BundleFile entry:manifest.getScripts()) {
                checkEntry(entries,expected,entry,"sql/");
                if (!entry.getName().toLowerCase(Locale.ROOT).endsWith(".sql") || !sqlNames.add(entry.getName().toLowerCase(Locale.ROOT)) || entry.getSize()>2*1024*1024)
                    throw new IllegalArgumentException("SQL 清单存在无效文件、重复文件或超过 2 MiB");
                validateSql(entries.get(entry.getEntry()), entry.getName());
            }
            if (!entries.keySet().equals(expected)) throw new IllegalArgumentException("ZIP 存在未声明的文件，拒绝导入");
            return new PreparedImport(stage, uploaded, manifest, project, entries, ProjectResourceStorage.hash(uploaded));
        } catch (com.fasterxml.jackson.core.JsonProcessingException | ZipException | java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException("导入文件格式损坏或不是 UTF-8，请检查 JSON / ZIP 内容",e);
        }
    }

    private ImportPreview buildPreview(PreparedImport prepared, String ticket) throws IOException {
        ImportPreview preview = new ImportPreview();
        preview.setTicket(ticket);
        JsonNode project = ProjectWorkspaceMigration.resolve(prepared.project, console.roots(), mapper, preview.getWorkspacePathChanges());
        String code = project.path("code").asText();
        DeployConfig existing = configs.getConfigByCode(code).orElse(null);
        Long existingId = existing == null ? null : existing.getId();
        preview.setCode(code);
        preview.setName(project.path("name").asText());
        preview.setConfigId(existingId);
        preview.setReleaseVersion(prepared.manifest.getReleaseVersion());
        preview.setDeployPath(existing == null ? project.path("deployPath").asText() : existing.getDeployPath());
        preview.setWorkingDirectory(existing == null ? project.path("workingDirectory").asText() : existing.getWorkingDirectory());
        preview.setDeployType(project.path("compatibilityDeployType").asText("BACKEND"));
        if (prepared.manifest.getDockerImage() != null) preview.setImageReference(dockerReference(project));
        for (BundleFile entry : prepared.manifest.getArtifacts()) {
            ImportArtifact artifact = new ImportArtifact();
            artifact.setEntry(entry.getEntry());
            artifact.setName(entry.getName());
            artifact.setSize(entry.getSize());
            artifact.setGitBranch(entry.getGitBranch());
            artifact.setGitCommit(entry.getGitCommit());
            artifact.setBuildSource(entry.getBuildSource());
            preview.getArtifacts().add(artifact);
        }
        ProjectProfile profile = mapper.treeToValue(project.get("profile"), ProjectProfile.class);
        Set<String> retained = retainedParameters(existingId);
        filterWorkspaceChanges(preview.getWorkspacePathChanges(), profile, retained, existing != null);
        ProjectProfile masked = console.previewImportProfile(existingId, profile);
        for (Parameter parameter : masked.getParameters()) {
            if (!retained.contains(parameter.getName())) preview.getParameters().add(parameter);
        }
        priorRelease(prepared, existing);
        Map<String, ProjectSqlScript> local = localScripts(existingId);
        for (BundleFile entry : prepared.manifest.getScripts()) {
            ProjectSqlScript previous = local.get(entry.getName().toLowerCase(Locale.ROOT));
            validateScriptName(entry.getName(), previous);
            ImportScript script = new ImportScript();
            script.setName(entry.getName());
            script.setSha256(entry.getSha256());
            script.setPreviousSha256(previous == null ? null : previous.getSha256());
            script.setAdded(previous == null);
            script.setChanged(previous != null && !entry.getSha256().equals(previous.getSha256()));
            preview.getScripts().add(script);
        }
        preview.getScripts().sort(Comparator.comparing(ImportScript::getName));
        return preview;
    }

    private Set<String> retainedParameters(Long id) {
        Set<String> retained = new HashSet<>();
        if (id != null) console.profile(id).getParameters().forEach(parameter -> retained.add(parameter.getName()));
        return retained;
    }

    private void filterWorkspaceChanges(List<WorkspacePathChange> changes, ProjectProfile profile,
            Set<String> retained, boolean preserveWorkspace) {
        changes.removeIf(change -> {
            String field = change.getField();
            if (preserveWorkspace && ("/deployPath".equals(field) || "/workingDirectory".equals(field))) return true;
            if (!field.startsWith("/profile/parameters/")) return false;
            int index = Integer.parseInt(field.split("/")[3]);
            return retained.contains(profile.getParameters().get(index).getName());
        });
    }

    private Map<String, ProjectSqlScript> localScripts(Long id) {
        Map<String, ProjectSqlScript> local = new HashMap<>();
        if (id != null) {
            for (ProjectSqlScript script : scripts.all(id)) {
                local.put(script.getFileName().toLowerCase(Locale.ROOT), script);
            }
        }
        return local;
    }

    private void validateScriptName(String name, ProjectSqlScript previous) {
        if (previous != null && !name.equals(previous.getFileName()))
            throw new IllegalArgumentException("脚本名大小写冲突，请使用跨平台唯一的文件名："+name);
    }

    private void validateSql(Path path, String name) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        String sql = StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        if (sql.trim().isEmpty() || sql.indexOf(0) >= 0) throw new IllegalArgumentException("SQL 文件内容无效："+name);
    }

    private ProjectRelease priorRelease(PreparedImport prepared, DeployConfig existing) {
        if (existing == null || prepared.manifest == null) return null;
        ProjectRelease prior = releases.lambdaQuery().eq(ProjectRelease::getConfigId, existing.getId())
                .eq(ProjectRelease::getVersion, prepared.manifest.getReleaseVersion()).one();
        if (prior != null && !prior.getSha256().equals(prepared.archiveHash))
            throw new IllegalArgumentException("相同服务版本号对应不同 ZIP，请使用新的版本号后发布");
        return prior;
    }

    private ImportResult apply(PreparedImport prepared, boolean guided, Map<String, String> overrides) throws IOException {
        Manifest manifest = prepared.manifest;
        Map<String,Path> entries = prepared.entries;
        Path uploadedZip = prepared.archive;
        List<WorkspacePathChange> workspaceChanges = new ArrayList<>();
        JsonNode project = ProjectWorkspaceMigration.resolve(prepared.project, console.roots(), mapper, workspaceChanges);
        String code=project.path("code").asText();
        DeployConfig existing=configs.getConfigByCode(code).orElse(null);
        DeployConfig config=existing==null?new DeployConfig():mapper.convertValue(existing,DeployConfig.class);
        boolean preserveWorkspace = guided && existing != null;
        config.setCode(code); config.setName(project.path("name").asText());
        if (!preserveWorkspace) {
            config.setDeployPath(project.path("deployPath").asText());
            config.setWorkingDirectory(project.path("workingDirectory").asText());
        }
        config.setFilePattern(project.path("filePattern").asText()); config.setCommand(project.path("command").asText());
        config.setCommandExecutor(project.path("commandExecutor").asText("AUTO"));
        config.setDeployType(project.path("compatibilityDeployType").asText("BACKEND"));
        if (isDocker(config.getDeployType())) {
            config.setDeployPath(storage.directory("artifact", code).toString());
            config.setWorkingDirectory("");
        }
        if (project.has("preservePaths")) config.setFrontendPreservePaths(Arrays.asList(mapper.convertValue(project.get("preservePaths"),String[].class)));
        ProjectProfile profile=mapper.treeToValue(project.get("profile"),ProjectProfile.class);
        Long existingId = existing == null ? null : existing.getId();
        Set<String> retained = retainedParameters(existingId);
        if (!overrides.isEmpty()) {
            for (Parameter parameter : profile.getParameters()) {
                if (!retained.contains(parameter.getName()) && overrides.containsKey(parameter.getName()))
                    parameter.setValue(overrides.get(parameter.getName()));
            }
        }
        Map<String, ProjectSqlScript> local = localScripts(existingId);
        if (manifest!=null) for(BundleFile entry:manifest.getScripts()) {
            validateScriptName(entry.getName(), local.get(entry.getName().toLowerCase(Locale.ROOT)));
            Path target=storage.file("db/lib",code,entry.getName());
            if (Files.exists(target,LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))
                throw new IllegalArgumentException("脚本路径不是普通文件："+entry.getName());
        }
        ProjectRelease priorRelease = priorRelease(prepared, existing);
        List<Path> created=new ArrayList<>(); Map<Path,Path> replaced=new LinkedHashMap<>(); ImportResult result=new ImportResult(); result.setCode(code); result.setUpdated(existing!=null);
        filterWorkspaceChanges(workspaceChanges, profile, retained, preserveWorkspace);
        result.setWorkspacePathChanges(workspaceChanges);
        JsonNode dependencies = manifest == null ? null : manifest.getDependencies();
        if (dependencies != null && !dependencies.isNull()) {
            result.setMessage("已导入配置与资源及"+("DELTA".equals(dependencies.path("mode").asText())?"增量":"完整")+"依赖；部署解包时校验运行环境、依赖摘要与前置版本，未启动服务，未执行 SQL");
        }
        if (manifest != null && manifest.getDockerImage() != null) {
            requireImageAccess();
            String reference = dockerReference(project);
            dockerImages.loadForProject(reference, entries.get(DOCKER_IMAGE_ENTRY));
            result.setMessage("已导入服务配置及镜像 " + reference + "。可在服务页面启动或更新容器。");
        }
        synchronized (console) {
        try {
            ImportResult imported=transaction.execute(status -> {
                configs.saveConfig(config); result.setConfigId(config.getId());
                console.importProfile(config.getId(),profile,existing!=null);
                try {
                    if (manifest!=null) {
                        if (priorRelease==null) {
                            String releaseName=code+"-"+manifest.getReleaseVersion()+"-"+UUID.randomUUID().toString().substring(0,8)+".zip";
                            Path releaseFile=storage.file("artifact",code,releaseName);
                            Files.copy(uploadedZip,releaseFile); created.add(releaseFile);
                            ProjectRelease importedRelease=new ProjectRelease(); importedRelease.setConfigId(config.getId());
                            importedRelease.setVersion(manifest.getReleaseVersion()); importedRelease.setFileName(releaseName);
                            importedRelease.setSha256(prepared.archiveHash); importedRelease.setSize(Files.size(releaseFile));
                            importedRelease.setCreateTime(LocalDateTime.now()); importedRelease.setUpdateTime(LocalDateTime.now());
                            if (!releases.save(importedRelease)) throw new IllegalStateException("导入版本制品登记失败");
                        }
                        for (BundleFile entry:manifest.getArtifacts()) {
                            String extension=entry.getName().lastIndexOf('.')<0?"":entry.getName().substring(entry.getName().lastIndexOf('.'));
                            Path target=storage.file("artifact",code,UUID.randomUUID()+extension);
                            Files.copy(entries.get(entry.getEntry()),target); created.add(target);
                            UploadedFile record=new UploadedFile(); record.setConfigId(config.getId()); record.setName(entry.getName()); record.setPath(target.toString());
                            record.setSize(entry.getSize());
                            ArtifactBuildSource.apply(record, entry.getGitBranch(), entry.getGitCommit(), entry.getBuildSource());
                            record.setContentType(ReleaseArtifact.contentType(manifest.getReleaseVersion(),
                                    dependencies == null ? null : dependencies.path("mode").asText(null)));
                            record.setStatus(UploadedFile.FileStatus.UN_DEPLOYED.getValue());
                            record.setUploadTime(LocalDateTime.now()); record.setCreateTime(LocalDateTime.now()); record.setUpdateTime(LocalDateTime.now());
                            if (!artifacts.save(record)) throw new IllegalStateException("导入资源登记失败"); result.setAddedArtifacts(result.getAddedArtifacts()+1);
                            result.getArtifactIds().put(entry.getEntry(), record.getId());
                        }
                        for (BundleFile entry:manifest.getScripts()) {
                            ProjectSqlScript old=local.get(entry.getName().toLowerCase(Locale.ROOT));
                            Path target=storage.file("db/lib",code,entry.getName());
                            if (old!=null && entry.getSha256().equals(old.getSha256())
                                    && Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS)
                                    && entry.getSha256().equals(ProjectResourceStorage.hash(target))) {
                                result.getScriptIds().put(entry.getName(), old.getId().toString());
                                continue;
                            }
                            if (Files.exists(target,LinkOption.NOFOLLOW_LINKS)) {
                                if (!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))
                                    throw new IllegalArgumentException("脚本路径不是普通文件："+entry.getName());
                                Path backup=Files.createTempFile(target.getParent(),".sql-import-backup-",".tmp");
                                try { Files.copy(target,backup,StandardCopyOption.REPLACE_EXISTING); }
                                catch (IOException backupError) { Files.deleteIfExists(backup); throw backupError; }
                                replaced.put(target,backup);
                            } else created.add(target);
                            ProjectSqlScript saved = scripts.importScript(config.getId(),new PathUpload(entries.get(entry.getEntry()),entry.getName()));
                            result.getScriptIds().put(entry.getName(), saved.getId().toString());
                            if (old==null) result.setAddedScripts(result.getAddedScripts()+1);
                        }
                    }
                    return result;
                } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            });
            for (Path backup:replaced.values()) {
                try { Files.deleteIfExists(backup); }
                catch (IOException cleanupError) { LOG.warn("脚本已导入，原文件备份清理失败：{}",backup,cleanupError); }
            }
            return imported;
        } catch (RuntimeException e) {
            for (Path path:created) try { Files.deleteIfExists(path); } catch(IOException cleanupError) { e.addSuppressed(cleanupError); }
            for (Map.Entry<Path,Path> backup:replaced.entrySet()) {
                try { Files.move(backup.getValue(),backup.getKey(),StandardCopyOption.REPLACE_EXISTING); }
                catch (IOException restoreError) { e.addSuppressed(restoreError); }
            }
            console.load(); throw e;
        }
        }
    }
    private Map<String,Path> unzip(MultipartFile file,Path stage) throws IOException {
        Map<String,Path> result=new LinkedHashMap<>(); Set<String> names=new HashSet<>(); long total=0; int count=0;
        try (ZipInputStream zip=new ZipInputStream(file.getInputStream(),StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry=zip.getNextEntry())!=null) {
                if (++count>MAX_ENTRIES) throw new IllegalArgumentException("ZIP 文件数量超过限制");
                String name=entry.getName();
                if (name==null || name.length()>300 || name.startsWith("/") || name.contains("\\") || name.contains(":") || name.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("ZIP 包含不安全路径");
                for (String part:name.split("/")) if ("..".equals(part) || ".".equals(part) || part.isEmpty()) throw new IllegalArgumentException("ZIP 路径穿越或空目录名");
                if (!names.add(name.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("ZIP 文件名重复");
                if (entry.isDirectory()) { zip.closeEntry(); continue; }
                Path target=stage.resolve(String.valueOf(count));
                try (OutputStream out=Files.newOutputStream(target,StandardOpenOption.CREATE_NEW)) {
                    total+=ProjectResourceStorage.copy(zip,out,Math.min(MAX_ARCHIVE,MAX_EXPANDED-total));
                }
                result.put(name,target); zip.closeEntry();
            }
        }
        return result;
    }
    private JsonNode readProject(InputStream input) throws IOException {
        byte[] bytes;
        try (InputStream in=input; ByteArrayOutputStream out=new ByteArrayOutputStream()) { ProjectResourceStorage.copy(in,out,MAX_JSON); bytes=out.toByteArray(); }
        JsonNode node=mapper.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        if (node==null || !node.isObject() || !"shipyard-project".equals(node.path("format").asText()) || node.path("version").asInt()!=1
                || !node.path("code").asText().matches("(?![0-9]+$)[A-Za-z0-9][A-Za-z0-9._-]{0,63}") || !node.path("profile").isObject())
            throw new IllegalArgumentException("不是受支持的 Shipyard 服务配置 JSON");
        if (PlatformUpdateSettingsService.CONFIG_CODE.equals(node.path("code").asText()))
            throw new IllegalArgumentException("请在环境准备中执行平台更新");
        return node;
    }
    private void checkEntry(Map<String,Path> entries,Set<String> expected,BundleFile entry,String prefix) throws IOException {
        if (entry==null || entry.getSha256()==null || !entry.getSha256().matches("[0-9a-f]{64}")) throw new IllegalArgumentException("清单包含空条目或无效摘要");
        if(entry.getSourceSha256()!=null && !entry.getSourceSha256().matches("[0-9a-f]{64}")) throw new IllegalArgumentException("原始业务制品摘要无效");
        ProjectResourceStorage.validateName(entry.getName());
        if (entry.getEntry()==null || !entry.getEntry().startsWith(prefix) || !entry.getEntry().endsWith("/"+entry.getName())
                || !expected.add(entry.getEntry()) || !entries.containsKey(entry.getEntry())) throw new IllegalArgumentException("版本文件声明不匹配");
        verifyFile(entries.get(entry.getEntry()),entry);
    }
    private BundleFile bundle(String name,String entry,Path path) throws IOException {
        BundleFile f=new BundleFile(); f.setName(name); f.setEntry(entry); f.setSize(Files.size(path)); f.setSha256(ProjectResourceStorage.hash(path)); return f;
    }
    private void verifyFile(Path path,BundleFile entry) throws IOException {
        if (entry.getSize()<0 || Files.size(path)!=entry.getSize() || !ProjectResourceStorage.hash(path).equals(entry.getSha256())) throw new IllegalArgumentException("文件大小或摘要不匹配："+entry.getName());
    }
    private Path artifactPath(UploadedFile record) throws IOException {
        Path path=Paths.get(record.getPath()).toAbsolutePath().normalize();
        for (Path p=path;p!=null;p=p.getParent()) if (Files.isSymbolicLink(p)) throw new IllegalArgumentException("资源不能为符号链接");
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("资源文件不存在："+record.getName()); return path;
    }
    private static void write(ZipOutputStream out,String name,byte[] data) throws IOException { out.putNextEntry(new ZipEntry(name)); out.write(data); out.closeEntry(); }
    private static String hashBytes(byte[] bytes) {
        try { StringBuilder s=new StringBuilder(); for(byte b:java.security.MessageDigest.getInstance("SHA-256").digest(bytes)) s.append(String.format("%02x",b&255)); return s.toString(); }
        catch(java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static void cleanup(Path dir) throws IOException {
        try(java.util.stream.Stream<Path> files=Files.walk(dir)) {
            for(Path p:(Iterable<Path>)files.sorted(Comparator.reverseOrder())::iterator) Files.deleteIfExists(p);
        }
    }
    private static void cleanupStage(Path stage) {
        try { cleanup(stage); }
        catch (IOException e) { LOG.warn("发布暂存文件清理失败：{}", stage, e); }
    }
    /** 发布包内受限临时文件适配，不将大资源读入内存。 */
    private static class PathUpload implements MultipartFile {
        private final Path path; private final String name;
        PathUpload(Path path,String name) { this.path=path; this.name=name; }
        /** @return 表单名 */ public String getName() { return "file"; }
        /** @return 原始脚本名 */ public String getOriginalFilename() { return name; }
        /** @return SQL 文本类型 */ public String getContentType() { return "application/sql"; }
        /** @return 是否为空 */ public boolean isEmpty() { return getSize()==0; }
        /** @return 文件字节数 */ public long getSize() { try { return Files.size(path); } catch(IOException e) { throw new UncheckedIOException(e); } }
        /** @return 文件字节 @throws IOException 无法读取 */ public byte[] getBytes() throws IOException { return Files.readAllBytes(path); }
        /** @return 输入流 @throws IOException 无法读取 */ public InputStream getInputStream() throws IOException { return Files.newInputStream(path); }
        /** @param dest 目标文件 @throws IOException 无法复制 */ public void transferTo(File dest) throws IOException { Files.copy(path,dest.toPath()); }
    }
}
