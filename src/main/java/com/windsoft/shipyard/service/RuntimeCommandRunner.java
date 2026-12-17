package com.windsoft.shipyard.service;

import org.springframework.stereotype.Component;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutionException;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import javax.annotation.PreDestroy;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 执行有界超时和输出上限的运行管理命令
 */
@Component
public class RuntimeCommandRunner {
    private static final String RUNTIME_MESSAGE_1 = "运行命令输出超过 128KB，请精简脚本输出";
    private static final String RUNTIME_MESSAGE_2 = "读取运行命令输出失败";
    private static final String RUNTIME_MESSAGE_3 = "启动脚本未关闭后台进程输出，请将后台标准输入输出重定向到日志文件";
    private static final int OUTPUT_CLOSE_WAIT_MS = 500;
    private final ThreadPoolExecutor outputExecutor = createOutputExecutor();

    private static ThreadPoolExecutor createOutputExecutor() {
        CustomizableThreadFactory factory = new CustomizableThreadFactory("runtime-command-output-");
        factory.setDaemon(true);
        return new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    /** 停止输出读取线程池，避免应用关闭后保留后台任务。 */
    @PreDestroy
    public void close() { outputExecutor.shutdownNow(); }

    private static final int OUTPUT_LIMIT = 131072;

    /**
     * 执行参数数组，不拼接外部标识为 shell 命令。
     * @param command 完整命令参数
     * @param directory 可选的工作目录
     * @param timeoutSeconds 最大执行秒数
     * @return 命令输出与退出状态
     * @throws IllegalStateException 无法启动、超时、输出超限或线程中断
     */
    public Result run(List<String> command, Path directory, int timeoutSeconds) {
        return run(command, directory, timeoutSeconds, java.util.Collections.emptyMap());
    }

    /** 执行参数数组并传入环境，避免环境值被 shell 解释。
     * @param command 参数数组
     * @param directory 工作目录
     * @param timeoutSeconds 超时秒数
     * @param environment 项目环境变量
     * @return 命令执行结果
     * @throws IllegalStateException 执行失败
     */
    public Result run(List<String> command, Path directory, int timeoutSeconds, java.util.Map<String,String> environment) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.environment().putAll(environment);
            if (directory != null) { builder.directory(directory.toFile()); }
            process = builder.start();
            final InputStream stream = process.getInputStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            boolean[] overflow = {false};
            IOException[] readError = {null};
            Future<?> reader = outputExecutor.submit(() -> {
                try (InputStream input = stream) {
                    byte[] buffer = new byte[4096];
                    int length;
                    while ((length = input.read(buffer)) != -1) {
                        if (bytes.size() + length <= OUTPUT_LIMIT) { bytes.write(buffer, 0, length); }
                        else { overflow[0] = true; }
                    }
                } catch (IOException ex) { readError[0] = ex; }
            });
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("运行命令超时；结果未知，请检查后再绑定，勿重复启动");
            }
            try { reader.get(1000, TimeUnit.MILLISECONDS); }
            catch (TimeoutException ex) { stream.close(); reader.cancel(true); throw new IllegalStateException("启动脚本未关闭后台进程输出，请重定向到日志文件", ex); }
            if (readError[0] != null) { throw new IOException(RUNTIME_MESSAGE_2, readError[0]); }
            if (overflow[0]) { throw new IllegalStateException(RUNTIME_MESSAGE_1); }
            return new Result(process.exitValue(), new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        } catch (ExecutionException ex) {
            throw new IllegalStateException("读取运行命令输出失败", ex);
        } catch (InterruptedException ex) {
            if (process != null) { process.destroyForcibly(); }
            Thread.currentThread().interrupt();
            throw new IllegalStateException("运行操作被中断，请检查实例状态", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("无法执行运行管理命令，请检查 CLI、权限和工作目录", ex);
        }
    }

    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 运行命令执行结果
     */
    public static class Result {
        private final int exitCode;
        private final String output;
        /**
         * 构建命令结果。
         * @param exitCode 进程退出码
         * @param output 合并的标准输出与错误输出
         */
        public Result(int exitCode, String output) { this.exitCode = exitCode; this.output = output; }
        /** @return 命令退出码 */
        public int getExitCode() { return exitCode; }
        /** @return 命令输出 */
        public String getOutput() { return output; }
    }
}
