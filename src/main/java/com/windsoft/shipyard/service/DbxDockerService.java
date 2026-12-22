package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-12-02
 * @description 管理本地 DBX 官方镜像及其独立持久化容器
 */
@Service
public class DbxDockerService {
    @org.springframework.beans.factory.annotation.Autowired
    private ImageArtifactStore artifacts;
    private static final String NAME = "shipyard-dbx";
    private static final String MANAGED = "io.shipyard.dbx.managed";
    private static final String ROOT = "io.shipyard.dbx.root";
    private static final String PORT = "io.shipyard.dbx.port";
    private static final String IMAGE = "io.shipyard.dbx.image";
    private static final String ENV_FILE = "dbx.env";
    private final RuntimeCommandRunner commands;
    private final ObjectMapper mapper;
    private final ServiceProxyService proxy;

    /**
     * 注入 Docker 命令执行、配置解析及代理服务。
     * @param commands 有界命令执行器
     * @param mapper JSON 解析器
     * @param proxy 代理服务
     */
    public DbxDockerService(RuntimeCommandRunner commands, ObjectMapper mapper, ServiceProxyService proxy) {
        this.commands = commands;
        this.mapper = mapper;
        this.proxy = proxy;
    }

    DbxLifecycleService.State state(String defaultRoot) throws IOException {
        RuntimeCommandRunner.Result list;
        try {
            list = run(4, "ps", "-a", "--filter", "name=^/" + NAME + "$", "--format", "{{.Names}}");
        } catch (IllegalStateException ex) {
            return absent(defaultRoot, false);
        }
        if (list.getExitCode() != 0) return absent(defaultRoot, false);
        if (!Arrays.asList(list.getOutput().trim().split("\\R")).contains(NAME)) return absent(defaultRoot, true);
        JsonNode container = inspect();
        JsonNode details = container.path("State");
        JsonNode labels = container.path("Config").path("Labels");
        boolean managed = "true".equals(labels.path(MANAGED).asText());
        JsonNode binding = container.path("Bindings").path("4224/tcp").path(0);
        int port = binding.path("HostPort").asInt();
        String host = binding.path("HostIp").asText();
        String root = labels.path(ROOT).asText(defaultRoot);
        String status;
        switch (details.path("Status").asText()) {
            case "running": status = port > 0 && healthy(port) ? "running" : "unavailable"; break;
            case "created": status = "stopped"; break;
            case "exited": status = details.path("ExitCode").asInt() == 0 ? "stopped" : "failed"; break;
            case "restarting": status = "transitioning"; break;
            case "dead": status = "failed"; break;
            default: status = "unknown";
        }
        String image = container.path("Config").path("Image").asText();
        if (managed) image = labels.path(IMAGE).asText(image);
        return new DbxLifecycleService.State(true, status, root, port, managed, "docker", image,
                NAME, container.path("Id").asText(), details.path("Status").asText(), host,
                details.path("StartedAt").asText(), details.path("ExitCode").asInt());
    }

    private DbxLifecycleService.State absent(String root, boolean available) {
        return new DbxLifecycleService.State(false, "uninstalled", root, 4224, available, "docker", null);
    }

    DbxLifecycleService.State install(DbxLifecycleService.Settings settings, String defaultRoot) throws IOException {
        DbxLifecycleService.State current = state(defaultRoot);
        if (!current.isCanManage() || current.isInstalled()) throw conflict("Docker 不可用或 DBX 容器已存在");
        Path root = validate(settings);
        String image = settings.getImage();
        if (!isDbxImage(image)) {
            throw new IllegalArgumentException("请选择已导入的 DBX 镜像");
        }
        String imageId = nativeImage(image);
        prepare(root, settings.getPassword());
        boolean created = false;
        try {
            create(root, settings.getPort(), image, imageId, desiredHost());
            created = true;
            checked(30, "start", NAME);
            awaitHealthy(settings.getPort());
            saveProxy(settings.getPort());
        } catch (IOException | RuntimeException failure) {
            if (created) cleanup(NAME, failure);
            throw failure;
        }
        return state(defaultRoot);
    }

    DbxLifecycleService.State manage(String action, DbxLifecycleService.Settings settings, DbxLifecycleService.State current) throws IOException {
        if (!current.isCanManage()) throw conflict("同名容器不属于 Shipyard，无法修改");
        switch (action) {
            case "start":
            case "restart":
                DbxLifecycleService.Settings requested = settings == null ? new DbxLifecycleService.Settings() : settings;
                if (settings == null) {
                    requested.setInstallDir(current.getInstallDir());
                    requested.setPort(current.getPort());
                }
                if (!java.util.Objects.equals(requested.getInstallDir(), current.getInstallDir()) || requested.getPort() != current.getPort()
                        || !desiredHost().equals(current.getBindingHost())) {
                    reconfigure(requested, current);
                } else {
                    if ("start".equals(action)) checked(100, "start", NAME);
                    else checked(100, "restart", "--time", "90", NAME);
                    awaitHealthy(current.getPort());
                    saveProxy(current.getPort());
                }
                break;
            case "stop": checked(100, "stop", "--time", "90", NAME); break;
            case "uninstall":
                if (!"stopped".equals(current.getStatus())) checked(100, "stop", "--time", "90", NAME);
                checked(10, "rm", NAME);
                break;
            case "configure": reconfigure(settings, current); break;
            default: throw new IllegalArgumentException("不支持的 DBX 容器操作");
        }
        return state(current.getInstallDir());
    }

    private void reconfigure(DbxLifecycleService.Settings settings, DbxLifecycleService.State current) throws IOException {
        Path target = validate(settings);
        Path previous = Paths.get(current.getInstallDir());
        String host = desiredHost();
        if (target.equals(previous) && settings.getPort() == current.getPort() && host.equals(current.getBindingHost())) {
            checked(100, "restart", "--time", "90", NAME);
            awaitHealthy(current.getPort());
            saveProxy(current.getPort());
            return;
        }
        if (!target.equals(previous)) {
            if (target.startsWith(previous) || previous.startsWith(target)) throw new IllegalArgumentException("请选择独立的数据目录");
            if (Files.exists(target)) {
                try (java.util.stream.Stream<Path> children = Files.list(target)) {
                    if (children.findAny().isPresent()) throw new IllegalArgumentException("迁移目标必须为空目录");
                }
            }
        }
        JsonNode old = inspect();
        String imageId = old.path("Image").asText();
        boolean running = old.path("State").path("Running").asBoolean();
        String backupName = NAME + "-previous-" + java.util.UUID.randomUUID();
        if (running) checked(100, "stop", "--time", "90", NAME);
        boolean renamed = false;
        boolean created = false;
        try {
            if (!target.equals(previous)) {
                copyTree(previous.resolve("data"), target.resolve("data"));
                copyTree(previous.resolve("backups"), target.resolve("backups"));
                Files.copy(previous.resolve(ENV_FILE), target.resolve(ENV_FILE), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            }
            checked(10, "rename", NAME, backupName);
            renamed = true;
            create(target, settings.getPort(), current.getImage(), imageId, host);
            created = true;
            checked(30, "start", NAME);
            awaitHealthy(settings.getPort());
            saveProxy(settings.getPort());
        } catch (IOException | RuntimeException failure) {
            if (created) cleanup(NAME, failure);
            try {
                if (renamed) checked(10, "rename", backupName, NAME);
                if (running) checked(30, "start", NAME);
            } catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
        checked(10, "rm", backupName);
    }

    private void copyTree(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(target.resolve(source.relativize(directory)), PosixFilePermissions.asFileAttribute(Files.getPosixFilePermissions(directory)));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile()) throw new IOException("DBX 数据目录包含不支持迁移的文件类型");
                Files.copy(file, target.resolve(source.relativize(file)), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private Path validate(DbxLifecycleService.Settings settings) throws IOException {
        if (settings == null || settings.getInstallDir() == null || !settings.getInstallDir().startsWith("/")
                || settings.getInstallDir().contains(":") || settings.getInstallDir().contains(",")
                || settings.getInstallDir().chars().anyMatch(Character::isISOControl)
                || settings.getPort() < 1 || settings.getPort() > 65535) {
            throw new IllegalArgumentException("请选择 Linux 绝对数据目录及有效端口");
        }
        Path root = Paths.get(settings.getInstallDir()).normalize();
        if (root.getNameCount() < 2 || Files.isSymbolicLink(root)) throw new IllegalArgumentException("请选择专用 DBX 数据目录");
        ServiceProxyService.State state = proxy.state();
        if (settings.getPort() == state.getAccessPort() || settings.getPort() == state.getServicePort()) {
            throw new IllegalArgumentException("DBX 端口不能与平台端口相同");
        }
        return root;
    }

    private void prepare(Path root, String password) throws IOException {
        Files.createDirectories(root);
        Path data = root.resolve("data");
        Path backups = root.resolve("backups");
        if (Files.isSymbolicLink(data) || Files.isSymbolicLink(backups) || Files.isSymbolicLink(root.resolve(ENV_FILE))) {
            throw new IllegalArgumentException("DBX 数据目录或密码文件不能是符号链接");
        }
        Path env = root.resolve(ENV_FILE);
        if (!Files.exists(env, LinkOption.NOFOLLOW_LINKS)) {
            if (password == null || password.length() < 8 || password.length() > 128 || password.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("请输入 8–128 位 DBX 登录密码");
            }
            Path temporary = Files.createTempFile(root, ".dbx-", ".env", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try {
                Files.write(temporary, ("DBX_PASSWORD=" + password + "\n").getBytes(StandardCharsets.UTF_8));
                Files.move(temporary, env, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        if (!Files.isRegularFile(env, LinkOption.NOFOLLOW_LINKS) || Files.size(env) > 1024) {
            throw new IllegalArgumentException("DBX 登录密码配置无效");
        }
        List<String> credentials = Files.readAllLines(env, StandardCharsets.UTF_8);
        if (credentials.size() != 1 || !credentials.get(0).startsWith("DBX_PASSWORD=") || credentials.get(0).length() < 21) {
            throw new IllegalArgumentException("DBX 登录密码配置无效");
        }
        Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-------"));
        Files.createDirectories(data, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.createDirectories(backups, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    static boolean isDbxImage(String image) {
        return image != null && image.matches("(?:t8y2/dbx|docker\\.cnb\\.cool/dbxio\\.com/dbx|shipyard-dbx):[A-Za-z0-9_.-]{1,128}");
    }

    private String nativeImage(String reference) throws IOException {
        DockerRuntimePlatform daemon = DockerRuntimePlatform.daemon(commands);
        if (!daemon.supported()) throw new IllegalArgumentException("仅支持 Linux AMD64 / ARM64 Docker");
        if (artifacts != null) artifacts.ensurePresent(reference, daemon.reference());
        String result = checked(15, "image", "inspect", "--format", "{{.Id}} {{.Os}} {{.Architecture}}", reference);
        for (String line : result.split("\\R")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length == 3 && fields[0].matches("sha256:[a-f0-9]{64}")) {
                if (!daemon.matches(fields[1], fields[2])) throw new IllegalArgumentException("DBX 镜像架构与宿主机不一致");
                return fields[0];
            }
        }
        throw new IOException("无法识别 DBX 镜像");
    }

    private void create(Path root, int port, String reference, String imageId, String host) {
        String uid = commands.run(Arrays.asList("id", "-u"), null, 3).getOutput().trim();
        String gid = commands.run(Arrays.asList("id", "-g"), null, 3).getOutput().trim();
        if (!uid.matches("[0-9]+") || !gid.matches("[0-9]+")) throw new IllegalStateException("无法识别平台运行用户");
        checked(30, "create", "--pull=never", "--name", NAME, "--restart", "unless-stopped",
                "--stop-timeout", "90", "--user", uid + ":" + gid,
                "--label", MANAGED + "=true", "--label", ROOT + "=" + root,
                "--label", PORT + "=" + port, "--label", IMAGE + "=" + reference,
                "-p", host + ":" + port + ":4224", "--env-file", root.resolve(ENV_FILE).toString(),
                "-e", "DBX_DATA_DIR=/app/data", "-e", "DBX_BACKUP_ROOT=/app/backups", "-e", "HOME=/app/data",
                "-e", "DBX_BIND_ADDR=0.0.0.0", "-e", "DBX_PORT=4224", "-e", "DBX_PUBLIC_BASE_PATH=/apps/dbx",
                "-e", "DBX_DISABLE_PASSWORD=false", "-v", root.resolve("data") + ":/app/data",
                "-v", root.resolve("backups") + ":/app/backups", imageId);
    }

    private JsonNode inspect() throws IOException {
        // Only read non-secret Docker metadata.
        String output = checked(5, "container", "inspect", "--format",
                "{\"Id\":{{json .Id}},\"Image\":{{json .Image}},\"State\":{{json .State}},\"Bindings\":{{json .HostConfig.PortBindings}},\"Config\":{\"Image\":{{json .Config.Image}},\"Labels\":{{json .Config.Labels}}}}", NAME);
        return mapper.readTree(output.trim());
    }

    private String desiredHost() throws IOException {
        ServiceProxyService.State state = proxy.state();
        return state.isManaged() && "nginx".equals(state.getMode()) ? "127.0.0.1" : "0.0.0.0";
    }

    DbxLifecycleService.LogSnapshot logs() throws IOException {
        String output;
        boolean truncated = false;
        try {
            output = checked(10, "logs", "--tail", "100", "--timestamps", NAME);
        } catch (IllegalStateException ex) {
            output = checked(10, "logs", "--tail", "20", "--timestamps", NAME);
            truncated = true;
        }
        return new DbxLifecycleService.LogSnapshot(output, NAME, "CONTAINER", truncated, System.currentTimeMillis());
    }

    private void saveProxy(int port) throws IOException {
        synchronized (proxy) {
            ServiceProxyService.State state = proxy.state();
            if (!state.isManaged() || !"nginx".equals(state.getMode())) return;
            List<ServiceProxyService.Route> routes = new ArrayList<>(state.getRoutes());
            ServiceProxyService.Route dbx = routes.stream().filter(route -> "dbx".equals(route.getSlug())).findFirst().orElse(null);
            if (dbx == null) {
                dbx = new ServiceProxyService.Route();
                dbx.setSlug("dbx");
                dbx.setName("DBX 工作台");
                routes.add(dbx);
            }
            dbx.setPort(port);
            dbx.setPreservePrefix(true);
            proxy.save(routes);
        }
    }

    private boolean healthy(int port) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/apps/dbx/api/auth/check").openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            connection.setInstanceFollowRedirects(false);
            if (connection.getResponseCode() != 200) return false;
            try (java.io.InputStream body = connection.getInputStream()) {
                return mapper.readTree(body).path("required").asBoolean(false);
            }
        } catch (IOException ex) { return false; }
        finally { if (connection != null) connection.disconnect(); }
    }

    private void awaitHealthy(int port) {
        for (int attempt = 0; attempt < 30; attempt++) {
            if (healthy(port)) return;
            try { Thread.sleep(1000); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw conflict("等待 DBX 就绪被中断"); }
        }
        throw conflict("DBX 容器未就绪，请检查镜像及容器日志");
    }

    private void cleanup(String name, Throwable failure) {
        try { checked(30, "rm", "-f", name); }
        catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
    }

    private RuntimeCommandRunner.Result run(int timeout, String... args) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(Arrays.asList(args));
        return commands.run(command, null, timeout);
    }

    private String checked(int timeout, String... args) {
        RuntimeCommandRunner.Result result = run(timeout, args);
        if (result.getExitCode() != 0) throw conflict("Docker 操作失败：" + result.getOutput().trim());
        return result.getOutput();
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
