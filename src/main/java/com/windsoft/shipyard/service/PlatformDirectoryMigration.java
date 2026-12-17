package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-12-02
 * @description 从管理界面启动独立目录迁移进程并读取跨重启状态
 */
@Service
public class PlatformDirectoryMigration {
    private final Path root;
    private final DeploymentAdmissionService admission;
    private final PythonDependencyRepository repository;
    private final ObjectMapper mapper;
    private Process worker;

    /**
     * 初始化迁移服务。
     * @param environment 平台安装目录和运行环境
     * @param admission 发布任务互斥控制
     * @param repository 依赖仓库及其任务状态
     * @param mapper 状态文件序列化器
     */
    public PlatformDirectoryMigration(Environment environment, DeploymentAdmissionService admission,
                                      PythonDependencyRepository repository, ObjectMapper mapper) {
        String directory = environment.getProperty("SHIPYARD_INSTALL_DIR", "");
        this.root = directory.isEmpty() ? null : Paths.get(directory).toAbsolutePath().normalize();
        this.admission = admission;
        this.repository = repository;
        this.mapper = mapper;
    }

    /**
     * 返回迁移可用性和最近任务，重启后的目标实例也能读取。
     * @return 支持状态和最近任务
     * @throws IOException 迁移状态文件不可读
     */
    public synchronized JsonNode status() throws IOException {
        boolean supported = root != null && Files.isDirectory(Paths.get("/proc"));
        ObjectNode response = mapper.createObjectNode().put("supported", supported);
        if (supported) {
            Path state = root.resolve("updates/directory-migration.json");
            if (Files.isRegularFile(state, LinkOption.NOFOLLOW_LINKS)) response.set("job", mapper.readTree(state.toFile()));
        }
        return response;
    }

    /**
     * 为当前运行的 Linux 托管安装启动后台目录迁移。
     * @param directory 尚未存在的目标绝对路径
     * @return 已受理的迁移任务及目标目录
     * @throws IOException 无法准备或启动迁移执行进程
     * @throws IllegalArgumentException 安装方式、目标目录或执行状态不允许迁移
     */
    public synchronized JsonNode start(String directory) throws IOException {
        if (root == null || !Files.isDirectory(Paths.get("/proc"))) {
            throw new IllegalArgumentException("需要使用 shipyard.sh 管理的 Linux 安装");
        }
        if (directory == null || directory.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请填写目标绝对目录");
        }
        Path requested = Paths.get(directory).normalize();
        if (!requested.isAbsolute() || requested.getParent() == null || !Files.isDirectory(requested.getParent())) {
            throw new IllegalArgumentException("目标须为绝对路径且上级目录已存在");
        }
        Path source = root.toRealPath();
        Path target = requested.getParent().toRealPath().resolve(requested.getFileName());
        if (target.startsWith(source) || source.startsWith(target) || Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                || !Files.isWritable(target.getParent())) {
            throw new IllegalArgumentException("目标须为尚不存在的独立目录，且上级目录可写");
        }
        if (worker != null && worker.isAlive()) throw new IllegalArgumentException("已有工作目录迁移正在执行");
        admission.reserveDirectoryMigration();
        boolean repositoryReserved = false;
        try {
            repository.beginPlatformMigration();
            repositoryReserved = true;
            String id = UUID.randomUUID().toString();
            Path updates = source.resolve("updates");
            Files.createDirectories(updates);
            Path script = Files.createTempFile(updates, "shipyard-migrate-", ".sh");
            try (InputStream resource = getClass().getResourceAsStream("/runtime/shipyard-migrate.sh")) {
                if (resource == null) throw new IOException("缺少内置迁移脚本");
                Files.copy(resource, script, StandardCopyOption.REPLACE_EXISTING);
            }
            ObjectNode job = mapper.createObjectNode().put("id", id).put("state", "RUNNING")
                    .put("message", "正在准备迁移工作目录").put("target", target.toString());
            persist(updates, job);
            try {
                Process process = new ProcessBuilder("bash", script.toString(), "--source", source.toString(),
                        "--target", target.toString(), "--jar", source.resolve("app/shipyard-server.jar").toString(), "--request-id", id)
                        .directory(source.toFile()).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(updates.resolve("directory-migration.log").toFile()))
                        .redirectInput(new java.io.File("/dev/null")).start();
                worker = process;
                Thread observer = new Thread(() -> observe(process, updates, script, job), "platform-directory-migration");
                observer.setDaemon(true);
                observer.start();
            } catch (IOException | RuntimeException ex) {
                persist(updates, job.deepCopy().put("state", "FAILED").put("message", "无法执行迁移脚本：" + ex.getMessage()));
                throw ex;
            }
            return job;
        } catch (IOException | RuntimeException ex) {
            if (repositoryReserved) repository.endPlatformMigration();
            admission.restartFailed();
            throw ex;
        }
    }

    private void observe(Process process, Path updates, Path script, ObjectNode job) {
        try {
            if (process.waitFor() != 0) {
                JsonNode saved = mapper.readTree(updates.resolve("directory-migration.json").toFile());
                if ("RUNNING".equals(saved.path("state").asText()) && job.path("id").equals(saved.path("id"))) {
                    persist(updates, job.deepCopy().put("state", "FAILED")
                            .put("message", "迁移脚本执行失败，请检查 updates/directory-migration.log"));
                }
            }
            Files.deleteIfExists(script);
        } catch (IOException ex) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Unable to persist directory migration state", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            repository.endPlatformMigration();
            admission.restartFailed();
        }
    }

    private void persist(Path updates, ObjectNode job) throws IOException {
        Path staged = Files.createTempFile(updates, "directory-migration-", ".json");
        try {
            mapper.writeValue(staged.toFile(), job);
            Files.move(staged, updates.resolve("directory-migration.json"), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
