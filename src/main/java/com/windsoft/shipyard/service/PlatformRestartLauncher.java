package com.windsoft.shipyard.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * @author xiesong
 * @date 2026-08-13
 * @description 在发布结果落库后异步启动平台重启脚本
 */
@Slf4j
@Service
public class PlatformRestartLauncher {

    private static final String POWERSHELL_SUFFIX = ".ps1";
    private static final String BATCH_SUFFIX = ".bat";
    private static final String COMMAND_SUFFIX = ".cmd";

    private static final long RESTART_DELAY_MILLIS = 1500L;
    private static final boolean WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT)
            .contains("win");

    private final ScheduledExecutorService restartExecutor = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "platform-self-update-launcher");
        thread.setDaemon(false);
        return thread;
    });

    /**
     * 校验并安排平台启动脚本在当前发布请求完成后执行。
     *
     * @param startupScript 启动脚本绝对路径
     * @param deployedJar 已复制的平台 JAR 绝对路径
     * @throws IllegalArgumentException 脚本或 JAR 不存在时抛出
     */
    public void scheduleRestart(Path startupScript, Path deployedJar) {
        validateRestart(startupScript, deployedJar);
        Path normalizedScript = startupScript.toAbsolutePath().normalize();
        Path normalizedJar = deployedJar.toAbsolutePath().normalize();
        restartExecutor.schedule(
                () -> launch(normalizedScript, normalizedJar),
                RESTART_DELAY_MILLIS,
                TimeUnit.MILLISECONDS
        );
    }

    /**
     * 在发布结果落库前校验自启动依赖文件。
     *
     * @param startupScript 启动脚本绝对路径
     * @param deployedJar 已复制的平台 JAR 绝对路径
     * @throws IllegalArgumentException 脚本或 JAR 不存在时抛出
     */
    public void validateRestart(Path startupScript, Path deployedJar) {
        requireFile(startupScript, "启动脚本");
        requireFile(deployedJar, "平台部署包");
    }

    /**
     * 关闭尚未触发的平台重启任务。
     */
    @PreDestroy
    public void shutdown() {
        restartExecutor.shutdownNow();
    }

    private Path requireFile(Path file, String label) {
        if (file == null || !file.isAbsolute() || !Files.isRegularFile(file)) {
            throw new IllegalArgumentException(label + "不存在或不是有效文件: " + file);
        }
        return file.toAbsolutePath().normalize();
    }

    private void launch(Path startupScript, Path deployedJar) {
        String artifactName = deployedJar.getFileName().toString();
        String applicationName = artifactName.toLowerCase(Locale.ROOT).endsWith(".jar")
                ? artifactName.substring(0, artifactName.length() - 4)
                : artifactName;
        List<String> command = buildCommand(startupScript, applicationName, deployedJar);
        Path logFile = deployedJar.getParent().resolve("quick-deploy-self-update.log");
        try {
            ProcessBuilder processBuilder = new ProcessBuilder(command);
            processBuilder.directory(startupScript.getParent().toFile());
            processBuilder.redirectErrorStream(true);
            processBuilder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            processBuilder.start();
            log.info("Platform restart script started: script={}, application={}, jar={}",
                    startupScript, applicationName, deployedJar);
        } catch (IOException | RuntimeException ex) {
            log.error("Unable to start platform restart script: script={}, jar={}", startupScript, deployedJar, ex);
        }
    }

    private List<String> buildCommand(Path startupScript, String applicationName, Path deployedJar) {
        List<String> command = new ArrayList<>();
        String scriptName = startupScript.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!WINDOWS) {
            command.add("/bin/sh");
        } else if (scriptName.endsWith(POWERSHELL_SUFFIX)) {
            command.add("powershell.exe");
            command.add("-NoProfile");
            command.add("-ExecutionPolicy");
            command.add("Bypass");
            command.add("-File");
        } else if (scriptName.endsWith(BATCH_SUFFIX) || scriptName.endsWith(COMMAND_SUFFIX)) {
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add(startupScript.toString());
        command.add(applicationName);
        command.add(deployedJar.toString());
        return command;
    }
}
