package com.windsoft.shipyard.service;

import lombok.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-12-02
 * @description 查询并管理 Shipyard 安装的 DBX 系统服务
 */
@Service
public class DbxLifecycleService {
    private static final Path UNIT = Paths.get("/etc/systemd/system/shipyard-dbx.service");
    private static final String MARKER = "# Managed by the Shipyard DBX installer";
    private static final String UNIT_NAME = "shipyard-dbx.service";
    private static final String DEFAULT_ROOT = "/opt/shipyard-dbx";
    private static final int DEFAULT_PORT = 4224;
    private final Path platformRoot;
    private final boolean linux;
    private final RuntimeCommandRunner commands;
    private final ServiceProxyService proxy;
    private final DbxDockerService docker;

    /**
     * 读取平台的安装位置和本机服务管理依赖。
     * @param environment 平台启动环境
     * @param commands 有界命令执行器
     * @param proxy 本机代理规则服务
     * @param docker DBX 容器管理服务
     */
    public DbxLifecycleService(Environment environment, RuntimeCommandRunner commands, ServiceProxyService proxy, DbxDockerService docker) {
        this.commands = commands;
        this.proxy = proxy;
        this.docker = docker;
        this.linux = "Linux".equalsIgnoreCase(environment.getProperty("os.name", ""));
        String root = environment.getProperty("SHIPYARD_INSTALL_DIR", "");
        this.platformRoot = root.isEmpty() ? null : Paths.get(root).toAbsolutePath().normalize();
    }

    /**
     * 根据已注册的系统服务及 DBX 本机健康接口读取状态。
     * @return 安装位置、监听端口与运行状态
     * @throws IOException 无法读取已安装的服务配置
     */
    public State state() throws IOException {
        State configuration = configuration();
        if (linux) {
            String defaultRoot = platformRoot == null ? DEFAULT_ROOT : platformRoot.resolve("dbx").toString();
            State container = docker.state(defaultRoot);
            if (container.isInstalled() || !configuration.isInstalled()) return container;
        }
        if (!configuration.isInstalled()) return configuration;
        String status;
        try {
            RuntimeCommandRunner.Result result = commands.run(Arrays.asList("/usr/bin/systemctl", "is-active", UNIT_NAME), null, 3);
            switch (result.getOutput().trim()) {
                case "active": status = responds(configuration.getPort()) ? "running" : "unavailable"; break;
                case "activating": case "reloading": case "deactivating": status = "transitioning"; break;
                case "inactive": status = "stopped"; break;
                case "failed": status = "failed"; break;
                default: status = "unknown";
            }
        } catch (IllegalStateException ex) {
            status = "unknown";
        }
        return new State(true, status, configuration.getInstallDir(), configuration.getPort(), configuration.isCanManage());
    }

    /**
     * 执行指定的固定 DBX 管理操作，并同步已配置的 DBX 代理端口。
     * @param action 重启、修改配置或卸载
     * @param settings 修改后的安装位置和端口
     * @return 操作完成后的服务状态
     * @throws IOException 读取配置或更新代理失败
     * @throws ResponseStatusException 服务不可管理或操作失败
     * @throws IllegalArgumentException 操作或参数无效
     */
    public synchronized State manage(String action, Settings settings) throws IOException {
        State current = state();
        if ("install".equals(action)) {
            if (!linux) throw new ResponseStatusException(HttpStatus.CONFLICT, "仅支持 Linux Docker 主机");
            if (current.isInstalled()) throw new ResponseStatusException(HttpStatus.CONFLICT, "请先卸载现有 DBX 服务");
            return docker.install(settings, current.getInstallDir());
        }
        if (current.isInstalled() && "docker".equals(current.getMode())) return docker.manage(action, settings, current);
        if (!current.isInstalled()) throw new ResponseStatusException(HttpStatus.CONFLICT, "尚未安装 DBX");
        if (!current.isCanManage()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在 Linux 主机使用 sudo 执行管理命令");
        switch (action) {
            case "restart":
                if (settings == null) execute("--restart"); else configure(settings);
                break;
            case "uninstall": execute("--uninstall"); break;
            case "configure": configure(settings); break;
            default: throw new IllegalArgumentException("不支持的 DBX 管理操作");
        }
        return state();
    }

    /**
     * 查询当前 DBX 服务的最近日志。
     * @return 日志快照及读取时间
     * @throws IOException 容器状态读取失败
     * @throws ResponseStatusException 当前服务不可读取日志
     */
    public LogSnapshot logs() throws IOException {
        State current = state();
        if (!current.isInstalled() || !"docker".equals(current.getMode())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "尚无 DBX 容器日志");
        }
        return docker.logs();
    }

    private void configure(Settings settings) throws IOException {
        if (settings == null || settings.getInstallDir() == null || !settings.getInstallDir().startsWith("/")
                || settings.getPort() < 1 || settings.getPort() > 65535) {
            throw new IllegalArgumentException("请选择 Linux 绝对安装路径并输入 1–65535 的端口");
        }
        ServiceProxyService.State proxyState = proxy.state();
        if (settings.getPort() == proxyState.getAccessPort() || settings.getPort() == proxyState.getServicePort()) {
            throw new IllegalArgumentException("DBX 端口不能与平台入口或内部端口相同");
        }
        int requestedPort = settings.getPort();
        synchronized (proxy) {
            Integer previousProxyPort = proxy.updateDbxPort(requestedPort);
            try {
                execute("--configure", "--install-dir", settings.getInstallDir(), "--port", String.valueOf(requestedPort));
            } catch (IOException | RuntimeException failure) {
                if (previousProxyPort != null) {
                    try { proxy.updateDbxPort(previousProxyPort); }
                    catch (IOException | RuntimeException rollback) { failure.addSuppressed(rollback); }
                }
                throw failure;
            }
        }
    }

    private State configuration() throws IOException {
        String defaultRoot = platformRoot == null ? DEFAULT_ROOT : platformRoot.resolve("dbx").toString();
        State absent = new State(false, "uninstalled", defaultRoot, DEFAULT_PORT, false);
        if (!linux || !Files.isRegularFile(UNIT, LinkOption.NOFOLLOW_LINKS)) return absent;
        List<String> lines = Files.readAllLines(UNIT, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !MARKER.equals(lines.get(0))) return absent;
        String directory = value(lines, "WorkingDirectory=");
        String port = value(lines, "Environment=DBX_PORT=");
        Path release = Paths.get(directory);
        if (!release.isAbsolute() || release.getParent() == null || !port.matches("[1-9][0-9]{0,4}")) {
            throw new IOException("DBX 服务配置无效");
        }
        int listeningPort = Integer.parseInt(port);
        if (listeningPort > 65535) throw new IOException("DBX 服务端口无效");
        return new State(true, "unknown", release.getParent().toString(), listeningPort, runsAsRoot());
    }

    private static String value(List<String> lines, String key) throws IOException {
        for (String line : lines) {
            if (!line.startsWith(key)) continue;
            String value = line.substring(key.length());
            if (value.startsWith("\"") && value.endsWith("\"") && value.length() > 1) return value.substring(1, value.length() - 1);
            return value;
        }
        throw new IOException("DBX 服务配置缺少 " + key);
    }

    private boolean runsAsRoot() {
        try {
            for (String line : Files.readAllLines(Paths.get("/proc/self/status"), StandardCharsets.UTF_8)) {
                if (line.startsWith("Uid:")) return "0".equals(line.substring(4).trim().split("\\s+")[1]);
            }
        } catch (IOException ex) {
            return false;
        }
        return false;
    }

    private boolean responds(int port) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/apps/dbx/api/auth/check").openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(800);
            connection.setReadTimeout(800);
            if (connection.getResponseCode() != 200) return false;
            try (InputStream input = connection.getInputStream()) {
                byte[] bytes = new byte[512];
                int length = input.read(bytes);
                return length > 0 && new String(bytes, 0, length, StandardCharsets.UTF_8).contains("\"required\":true");
            }
        } catch (IOException ex) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void execute(String... args) throws IOException {
        Path script = Files.createTempFile("shipyard-dbx-", ".sh", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (InputStream source = new ClassPathResource("static/console/shipyard-dbx-install.sh").getInputStream()) {
                try (java.io.OutputStream output = Files.newOutputStream(script)) {
                    org.springframework.util.StreamUtils.copy(source, output);
                }
            }
            List<String> command = new ArrayList<>(Arrays.asList("/bin/bash", script.toString()));
            command.addAll(Arrays.asList(args));
            RuntimeCommandRunner.Result result = commands.run(command, null, 100,
                    java.util.Collections.singletonMap("PATH", "/usr/sbin:/usr/bin:/sbin:/bin"));
            if (result.getExitCode() != 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, result.getOutput().trim());
            }
        } finally {
            Files.deleteIfExists(script);
        }
    }

    @Value
    public static class State {
        boolean installed;
        String status;
        String installDir;
        int port;
        boolean canManage;
        String mode;
        String image;
        String containerName;
        String containerId;
        String dockerStatus;
        String bindingHost;
        String startedAt;
        int exitCode;

        State(boolean installed, String status, String installDir, int port, boolean canManage) {
            this(installed, status, installDir, port, canManage, "native", null);
        }

        State(boolean installed, String status, String installDir, int port, boolean canManage, String mode, String image) {
            this(installed, status, installDir, port, canManage, mode, image, null, null, null, null, null, 0);
        }

        State(boolean installed, String status, String installDir, int port, boolean canManage, String mode, String image,
              String containerName, String containerId, String dockerStatus, String bindingHost, String startedAt, int exitCode) {
            this.installed = installed;
            this.status = status;
            this.installDir = installDir;
            this.port = port;
            this.canManage = canManage;
            this.mode = mode;
            this.image = image;
            this.containerName = containerName;
            this.containerId = containerId;
            this.dockerStatus = dockerStatus;
            this.bindingHost = bindingHost;
            this.startedAt = startedAt;
            this.exitCode = exitCode;
        }
    }

    @Value
    public static class LogSnapshot {
        String content;
        String path;
        String source;
        boolean truncated;
        long checkedAt;
    }

    @lombok.Data
    public static class Settings {
        private String installDir;
        private int port;
        private String image;
        private String password;
    }
}
