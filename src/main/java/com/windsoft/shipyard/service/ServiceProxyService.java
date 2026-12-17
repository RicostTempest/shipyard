package com.windsoft.shipyard.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * @author xiesong
 * @date 2026-11-26
 * @description 管理本机服务代理规则并通过受控入口重载 Nginx
 */
@Service
public class ServiceProxyService {
    private static final String METADATA = "# shipyard-routes ";
    private static final TypeReference<List<Route>> ROUTES = new TypeReference<List<Route>>() { };
    private final ObjectMapper mapper;
    private final Path root;
    private final String mode;
    private final int publicPort;
    private final int internalPort;

    /**
     * 读取平台启动脚本注入的安装参数。
     * @param mapper 规则序列化器
     * @param environment 平台运行环境
     */
    public ServiceProxyService(ObjectMapper mapper, Environment environment) {
        this.mapper = mapper;
        String directory = environment.getProperty("SHIPYARD_INSTALL_DIR", "");
        root = directory.isEmpty() ? null : Paths.get(directory).toAbsolutePath().normalize();
        mode = "nginx".equals(environment.getProperty("SHIPYARD_DEPLOY_MODE")) ? "nginx" : "direct";
        publicPort = environment.getProperty("SHIPYARD_PUBLIC_PORT", Integer.class, 8210);
        internalPort = environment.getProperty("SHIPYARD_BACKEND_PORT", Integer.class, 18210);
    }

    /**
     * 查询启动方式和当前保存的代理规则。
     * @return 代理配置快照
     * @throws IOException 规则文件无法读取或解析
     */
    public synchronized State state() throws IOException {
        State state = new State();
        state.setManaged(root != null);
        state.setMode(mode);
        state.setAccessPort(publicPort);
        state.setServicePort(internalPort);
        state.setRoutes(root == null || !Files.exists(config()) ? Collections.emptyList() : readRoutes());
        return state;
    }

    /**
     * 保存整组代理规则，当前为代理模式时同时重载入口。
     * @param routes 表单提交的完整规则列表
     * @return 已保存的配置快照
     * @throws IOException 规则写入或重载失败
     * @throws IllegalArgumentException 路由参数无效或平台未由专用脚本启动
     */
    public synchronized State save(List<Route> routes) throws IOException {
        if (root == null) throw new IllegalArgumentException("请通过 Shipyard 专用脚本启动后再配置代理");
        validate(routes);
        Path path = config();
        if (routes.equals(readRoutes())) return state();
        byte[] previous = Files.exists(path) ? Files.readAllBytes(path) : new byte[0];
        String revision = UUID.randomUUID().toString();
        replace(path, render(routes, revision));
        if ("nginx".equals(mode)) {
            try {
                reload(revision);
            } catch (IOException failure) {
                replace(path, previous);
                try { reload(""); } catch (IOException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        }
        return state();
    }

    /**
     * 更新已有的 DBX 代理目标并保留同组其他规则。
     * @param port DBX 监听端口
     * @return 修改前的端口，未配置 DBX 代理时为空
     * @throws IOException 规则读取、保存或重载失败
     */
    synchronized Integer updateDbxPort(int port) throws IOException {
        if (root == null) return null;
        List<Route> routes = readRoutes();
        for (Route route : routes) {
            if (!"dbx".equals(route.getSlug()) || !route.isPreservePrefix()) continue;
            int previous = route.getPort();
            route.setPort(port);
            save(routes);
            return previous;
        }
        return null;
    }

    private Path config() {
        return root.resolve("conf/nginx/routes.conf");
    }

    private List<Route> readRoutes() throws IOException {
        if (!Files.exists(config())) return Collections.emptyList();
        try (java.io.BufferedReader reader = Files.newBufferedReader(config(), StandardCharsets.UTF_8)) {
            String line = reader.readLine();
            if (line == null) return Collections.emptyList();
            if (!line.startsWith(METADATA)) throw new IOException("代理配置文件格式无效");
            return mapper.readValue(line.substring(METADATA.length()), ROUTES);
        }
    }

    private void validate(List<Route> routes) {
        if (routes == null || routes.size() > 100) throw new IllegalArgumentException("服务代理最多保存 100 条规则");
        Set<String> used = new HashSet<>();
        for (Route route : routes) {
            if (route == null || route.slug == null || !route.slug.matches("[a-z0-9][a-z0-9-]{0,47}")) {
                throw new IllegalArgumentException("服务标识须使用 1–48 个小写字母、数字或短横线，并以字母或数字开头");
            }
            if (!used.add(route.slug)) throw new IllegalArgumentException("服务标识重复：" + route.slug);
            if (route.name == null || route.name.trim().isEmpty() || route.name.length() > 60
                    || route.name.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("服务名称须为 1–60 个可见字符");
            }
            if (route.port < 1 || route.port > 65535 || route.port == publicPort || route.port == internalPort) {
                throw new IllegalArgumentException("本机端口须为 1–65535，且不能使用平台入口或内部端口");
            }
        }
    }

    private byte[] render(List<Route> routes, String revision) throws IOException {
        StringBuilder text = new StringBuilder(METADATA).append(mapper.writeValueAsString(routes)).append('\n');
        text.append("location = /__shipyard_route_revision { return 200 \"").append(revision).append("\"; }\n");
        for (Route route : routes) {
            String prefix = "/apps/" + route.slug + "/";
            text.append("location = ").append(prefix, 0, prefix.length() - 1)
                    .append(" { return 308 ").append(prefix).append("$is_args$args; }\n");
            text.append("location ^~ ").append(prefix).append(" {\n")
                    .append("    auth_request /__shipyard_proxy_access;\n")
                    .append("    proxy_set_header Host $http_host;\n")
                    .append("    proxy_set_header X-Forwarded-Host $http_host;\n")
                    .append("    proxy_set_header X-Forwarded-Proto $scheme;\n")
                    .append("    proxy_set_header X-Forwarded-Prefix ").append(prefix, 0, prefix.length() - 1).append(";\n")
                    .append("    proxy_set_header Upgrade $http_upgrade;\n")
                    .append("    proxy_set_header Connection $shipyard_connection;\n")
                    .append("    proxy_set_header Authorization \"\";\n")
                    .append("    proxy_set_header X-CSRF-Token \"\";\n")
                    .append("    proxy_set_header Cookie $shipyard_app_cookie;\n")
                    .append("    proxy_ignore_headers X-Accel-Redirect;\n")
                    .append("    proxy_pass http://127.0.0.1:").append(route.port);
            if (route.preservePrefix) {
                text.append(";\n    proxy_cookie_path ~^/.* ").append(prefix).append(";\n");
            } else {
                text.append("/;\n    proxy_cookie_path / ").append(prefix).append(";\n");
            }
            text.append("}\n");
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void replace(Path path, byte[] payload) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".routes-", ".conf");
        try {
            Files.write(temporary, payload);
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void reload(String revision) throws IOException {
        Process process = new ProcessBuilder("bash", root.resolve("bin/shipyard.sh").toString(),
                "reload-proxy", revision).directory(root.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(root.resolve("logs/launcher.log").toFile())).start();
        try {
            if (process.waitFor(12, TimeUnit.SECONDS) && process.exitValue() == 0) return;
            process.destroyForcibly();
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("代理重载被中断", ex);
        }
        throw new IOException("Nginx 重载失败，已尝试恢复原配置。请查看 logs/launcher.log");
    }

    @Data
    public static class Route {
        private String slug;
        private String name;
        private int port;
        private boolean preservePrefix;
    }

    @Data
    public static class State {
        private boolean managed;
        private String mode;
        private int accessPort;
        private int servicePort;
        private List<Route> routes;
    }
}
