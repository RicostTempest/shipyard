package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.entity.DeployConfig;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2026-11-26
 * @description 保存独立启动安装的当前参数和下次更新目标
 */
final class ManagedPlatformLaunch {
    private static final String ARTIFACT = "shipyard-server.jar";
    private final Path root;
    private final Path plan;
    private final String mode;
    private final int accessPort;
    private final int servicePort;

    private ManagedPlatformLaunch(Path root, Environment env) {
        this.root = root;
        this.plan = root.resolve("updates/next-launch.conf");
        this.mode = env.getProperty("SHIPYARD_DEPLOY_MODE", "direct");
        this.accessPort = env.getProperty("SHIPYARD_PUBLIC_PORT", Integer.class, 8210);
        this.servicePort = env.getProperty("SHIPYARD_BACKEND_PORT", Integer.class, 8210);
    }

    static ManagedPlatformLaunch from(Environment env) {
        String directory = env.getProperty("SHIPYARD_INSTALL_DIR", "");
        return directory.isEmpty() ? null : new ManagedPlatformLaunch(Paths.get(directory).toAbsolutePath().normalize(), env);
    }

    boolean matches(DeployConfig config) {
        return stageDirectory().equals(config.getDeployPath()) && command().equals(config.getCommand())
                && ("^" + Pattern.quote(ARTIFACT) + "$").equals(config.getFilePattern())
                && DeployConfig.CommandExecutor.AUTO.getCode().equals(config.getCommandExecutor());
    }

    PlatformUpdateSettings settings() {
        Map<String, String> values = new HashMap<>();
        try {
            if (Files.isRegularFile(plan)) {
                for (String row : Files.readAllLines(plan, StandardCharsets.UTF_8)) {
                    int equal = row.indexOf('=');
                    if (equal > 0) values.put(row.substring(0, equal), row.substring(equal + 1));
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取下次更新的启动设置", ex);
        }
        PlatformUpdateSettings settings = new PlatformUpdateSettings(ARTIFACT, stageDirectory(), command());
        settings.setManaged(true);
        settings.setCurrentWorkDirectory(root.toString());
        settings.setCurrentMode(mode);
        settings.setCurrentAccessPort(accessPort);
        settings.setCurrentServicePort(servicePort);
        settings.setWorkDirectory(values.getOrDefault("work_directory", root.toString()));
        settings.setMode(values.getOrDefault("mode", mode));
        settings.setAccessPort(Integer.valueOf(values.getOrDefault("access_port", String.valueOf(accessPort))));
        settings.setServicePort(Integer.valueOf(values.getOrDefault("service_port", String.valueOf(servicePort))));
        return settings;
    }

    PlatformUpdateSettings save(PlatformUpdateSettings input) {
        if (input == null) throw new IllegalArgumentException("请填写工作目录和端口");
        Path destination = validateDirectory(input.getWorkDirectory());
        String targetMode = input.getMode();
        Integer targetAccess = input.getAccessPort();
        Integer targetService = input.getServicePort();
        if (!validPort(targetAccess) || !validPort(targetService)) throw new IllegalArgumentException("端口须为 1–65535");
        if (!("direct".equals(targetMode) || "nginx".equals(targetMode))) {
            throw new IllegalArgumentException("请选择直连模式或 Nginx 代理模式");
        }
        if ("direct".equals(targetMode) != targetAccess.equals(targetService)) {
            throw new IllegalArgumentException("直连模式两端口须一致，代理模式两端口须分开");
        }
        try {
            Path temporary = Files.createTempFile(plan.getParent(), ".launch-", ".conf");
            try {
                Files.write(temporary, Arrays.asList("work_directory=" + destination, "mode=" + targetMode,
                        "access_port=" + targetAccess, "service_port=" + targetService), StandardCharsets.UTF_8);
                Files.move(temporary, plan, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("无法保存下次更新的启动设置", ex);
        }
        return settings();
    }

    private Path validateDirectory(String input) {
        if (input == null || input.isEmpty() || input.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请填写绝对工作目录");
        }
        try {
            Path requested = Paths.get(input);
            if (!requested.isAbsolute()) throw new IllegalArgumentException("工作目录须为绝对路径");
            requested = requested.normalize();
            if (requested.equals(root)) return root;
            if (requested.getParent() == null || !Files.isDirectory(requested.getParent())) {
                throw new IllegalArgumentException("目标工作目录的上级目录须已存在");
            }
            Path parent = requested.getParent().toRealPath();
            Path destination = parent.resolve(requested.getFileName());
            if (destination.equals(root)) return root;
            if (destination.startsWith(root) || root.startsWith(destination) || Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("新工作目录须为尚不存在的独立目录");
            }
            if (!Files.isWritable(parent)) throw new IllegalArgumentException("目标目录的上级目录不可写");
            return destination;
        } catch (InvalidPathException | IOException ex) {
            throw new IllegalArgumentException("目标工作目录无效", ex);
        }
    }

    private static boolean validPort(Integer value) {
        return value != null && value >= 1 && value <= 65535;
    }

    private String stageDirectory() { return root.resolve("updates").toString(); }

    private String command() {
        return "bash '" + root.resolve("bin/shipyard.sh").toString().replace("'", "'\"'\"'") + "' apply-update";
    }
}
