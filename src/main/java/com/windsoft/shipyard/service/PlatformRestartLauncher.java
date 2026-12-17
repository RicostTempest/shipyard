package com.windsoft.shipyard.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * @author xiesong
 * @date 2026-08-13
 * @description 在发布结果落库后异步启动平台重启命令
 */
@Slf4j
@Service
public class PlatformRestartLauncher {

    private final DeploymentAdmissionService admission;

    /** 创建平台重启器。 @param admission 更新期间的发布互斥控制 */
    public PlatformRestartLauncher(DeploymentAdmissionService admission) { this.admission = admission; }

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
     * 校验并安排平台启动命令在当前发布请求完成后执行。
     *
     * @param startupCommand 完整启动命令，包含所需参数
     * @param deployedJar 已复制的平台 JAR 绝对路径
     * @throws IllegalArgumentException 命令无效或 JAR 不存在时抛出
     */
    public void scheduleRestart(String startupCommand, Path deployedJar) {
        validateRestart(startupCommand, deployedJar);
        String command = startupCommand;
        Path normalizedJar = deployedJar.toAbsolutePath().normalize();
        admission.restartScheduled();
        try {
            restartExecutor.schedule(
                    () -> launch(command, normalizedJar),
                    RESTART_DELAY_MILLIS,
                    TimeUnit.MILLISECONDS
            );
        } catch (RuntimeException ex) {
            admission.restartFailed();
            throw ex;
        }
    }

    /**
     * 在发布结果落库前校验完整命令和平台部署包。
     *
     * @param startupCommand 完整启动命令，包含所需参数
     * @param deployedJar 已复制的平台 JAR 绝对路径
     * @throws IllegalArgumentException 命令无效或 JAR 不存在时抛出
     */
    public void validateRestart(String startupCommand, Path deployedJar) {
        PlatformStartupCommand.validate(startupCommand);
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

    void launch(String startupCommand, Path deployedJar) {
        Path logFile = deployedJar.getParent().resolve("quick-deploy-self-update.log");
        try {
            appendStartupLog(logFile, "正在执行平台启动命令");
            ProcessBuilder processBuilder = new ProcessBuilder(PlatformStartupCommand.shellCommand(startupCommand, WINDOWS));
            processBuilder.directory(deployedJar.getParent().toFile());
            processBuilder.redirectErrorStream(true);
            processBuilder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            Process process = startProcess(processBuilder);
            restartExecutor.execute(() -> {
                try {
                    int exit = process.waitFor();
                    appendStartupLog(logFile, "启动命令已退出，退出码 " + exit + (exit == 0 ? "；新版本启动状态仍需核验" : ""));
                    if (exit != 0) {
                        admission.restartFailed();
                        log.error("Platform restart command failed with exit {}. See {}", exit, logFile);
                    }
                    // 命令成功返回并不证明新进程已接管，旧进程退出前保持准入锁。
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            log.info("Platform restart command started for jar={}. See {}", deployedJar, logFile);
        } catch (IOException | RuntimeException ex) {
            appendStartupLog(logFile, "无法启动平台命令: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            admission.restartFailed();
            log.error("Unable to start platform restart command for jar={}. See {}", deployedJar, logFile, ex);
        }
    }

    private void appendStartupLog(Path file, String message) {
        try {
            Files.write(file, ("\n[" + java.time.LocalDateTime.now() + "] " + message + "\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ex) { log.warn("Unable to append platform startup log", ex); }
    }

    Process startProcess(ProcessBuilder builder) throws IOException {
        return builder.start();
    }
}
