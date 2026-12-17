package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Locale;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 读取宿主进程身份或 Docker 容器健康状态并执行受控停止
 */
@Component
@RequiredArgsConstructor
public class RuntimeNativeAdapter {
    private static final String RUNTIME_MESSAGE_1 = "运行命令执行失败，请检查目标实例、服务账号权限及 Docker daemon";
    private static final String PROCESS_ID_PATTERN = "[1-9][0-9]{0,9}";
    private static final String RUNTIME_MESSAGE_3 = "容器身份已改变，请重新绑定";
    private static final String RUNTIME_MESSAGE_4 = "禁止停止 Shipyard 当前所在容器";
    private static final String CONTAINER_ID_PATTERN = "[a-f0-9]{12,64}";
    private static final String RUNTIME_MESSAGE_6 = "进程创建时间无效";
    private static final String PROCESS_TIMESTAMP_PATTERN = "[0-9T:.Z+\\-]+";
    private static final String RUNTIME_MESSAGE_8 = "PID 已被其他进程复用，拒绝停止，请重新绑定";
    private static final String RUNTIME_MESSAGE_9 = "禁止通过运行管理停止 Shipyard 自身";
    private static final String PROCESS_NAME_SEPARATOR = "@";
    private static final String STATE_STOPPED = "STOPPED";
    private static final String DOCKER_CREATED = "created";
    private static final String DOCKER_EXITED = "exited";
    private static final String STATE_RUNNING = "RUNNING";
    private static final String DOCKER_RESTARTING = "Restarting";
    private static final String DOCKER_PAUSED = "Paused";
    private static final String DOCKER_RUNNING = "Running";
    private static final String RUNTIME_MESSAGE_18 = "容器身份不匹配";
    private static final String CONTAINER_FULL_ID_PATTERN = "[a-f0-9]{64}";
    private static final String RUNTIME_MESSAGE_20 = "容器匹配不唯一";
    private static final String RUNTIME_MESSAGE_21 = "容器标识必须为有效 ID 或精确名称";
    private static final String CONTAINER_REFERENCE_PATTERN = "[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}";
    private static final String RUNTIME_MESSAGE_23 = "无法验证进程命令行";
    private static final String DEAD_PROCESS_STATE = "X";
    private static final String ZOMBIE_PROCESS_STATE = "Z";
    private static final String PROC_ROOT = "/proc";
    private static final String RUNTIME_MESSAGE_27 = "无权限读取进程创建时间或命令行，拒绝绑定";
    private static final int PROCESS_NOT_FOUND_EXIT = 3;
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private final RuntimeCommandRunner runner;
    private final ObjectMapper objectMapper;

    /**
     * 查询进程创建标识及命令行，防止 PID 复用误操作。
     * @param id 纯数字进程 ID
     * @return 不存在时为空，存在时返回身份
     * @throws Exception 操作系统无法安全验证身份时抛出
     */
    public Identity process(String id) throws Exception {
        requirePid(id);
        if (WINDOWS) {
            String script = "$p=Get-CimInstance Win32_Process -Filter 'ProcessId=" + id
                    + "';if($null -eq $p){exit 3};[pscustomobject]@{stamp=$p.CreationDate.ToUniversalTime().ToString('o');command=$p.CommandLine;name=$p.Name}|ConvertTo-Json -Compress";
            RuntimeCommandRunner.Result result = runner.run(Arrays.asList("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script), null, 5);
            if (result.getExitCode() == PROCESS_NOT_FOUND_EXIT) { return null; }
            requireSuccess(result);
            JsonNode node = objectMapper.readTree(result.getOutput());
            String stamp = node.path("stamp").asText();
            String command = node.path("command").asText();
            if (stamp.isEmpty() || command.isEmpty()) { throw new IllegalStateException(RUNTIME_MESSAGE_27); }
            return new Identity(id, stamp + "|" + command, "RUNNING", "UNKNOWN");
        }
        Path proc = Paths.get("/proc", id);
        if (Files.isDirectory(Paths.get(PROC_ROOT))) {
            if (!Files.exists(proc)) { return null; }
            String stat = new String(Files.readAllBytes(proc.resolve("stat")), StandardCharsets.UTF_8);
            String[] fields = stat.substring(stat.lastIndexOf(')') + 2).trim().split("\\s+");
            if (ZOMBIE_PROCESS_STATE.equals(fields[0]) || DEAD_PROCESS_STATE.equals(fields[0])) { return null; }
            String boot = new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/random/boot_id")), StandardCharsets.UTF_8).trim();
            String command = new String(Files.readAllBytes(proc.resolve("cmdline")), StandardCharsets.UTF_8);
            if (command.isEmpty()) { throw new IllegalStateException(RUNTIME_MESSAGE_23); }
            return new Identity(id, boot + "|" + fields[19] + "|" + command, "RUNNING", "UNKNOWN");
        }
        throw new IllegalStateException("仅支持 Linux /proc 或 Windows CIM 进程身份校验；其他系统请使用容器模式");
    }

    /**
     * 根据完整 ID、唯一短 ID 或明确容器名称查询 Docker 状态。
     * @param id 容器 ID 或不带斜线的精确容器名称
     * @return 容器完整身份与 Docker 健康状态，明确不存在时返回 null
     * @throws Exception CLI、daemon 或容器读取失败时抛出，不误报为停止
     */
    public Identity container(String id) throws Exception {
        if (id == null || !id.matches(CONTAINER_REFERENCE_PATTERN)) { throw new IllegalArgumentException(RUNTIME_MESSAGE_21); }
        RuntimeCommandRunner.Result result = runner.run(Arrays.asList("docker", "container", "inspect", id), null, 6);
        if (result.getExitCode() != 0 && result.getOutput() != null
                && result.getOutput().trim().matches("(?is)(?:\\[\\]\\s*)?(?:Error(?::| response from daemon:)\\s*)?"
                + "No such (?:container|object):\\s*/?" + java.util.regex.Pattern.quote(id))) return null;
        requireSuccess(result);
        JsonNode nodes = objectMapper.readTree(result.getOutput());
        if (!nodes.isArray() || nodes.size() != 1) { throw new IllegalStateException(RUNTIME_MESSAGE_20); }
        JsonNode node = nodes.get(0);
        String fullId = node.path("Id").asText();
        JsonNode state = node.path("State");
        boolean matches = id.matches("[a-f0-9]{12,64}") ? fullId.startsWith(id) : ("/" + id).equals(node.path("Name").asText());
        if (!fullId.matches(CONTAINER_FULL_ID_PATTERN) || !matches) { throw new IllegalStateException(RUNTIME_MESSAGE_18); }
        String health = state.path("Health").path("Status").asText("UNKNOWN").toUpperCase(Locale.ROOT);
        String dockerState = state.path("Status").asText();
        String status;
        if (state.path(DOCKER_RUNNING).asBoolean() && !state.path(DOCKER_PAUSED).asBoolean() && !state.path(DOCKER_RESTARTING).asBoolean()) { status = STATE_RUNNING; }
        else if (DOCKER_EXITED.equals(dockerState) || DOCKER_CREATED.equals(dockerState)) { status = STATE_STOPPED; }
        else { status = "UNKNOWN"; }
        String name = node.path("Name").asText().replaceFirst("^/", "");
        JsonNode labels = node.path("Config").path("Labels");
        String project = "1".equals(labels.path("io.pywork.managed").asText())
                ? labels.path("io.pywork.project").asText("") : "";
        return new Identity(fullId, fullId + "|" + node.path("Created").asText(), status, health, name, project);
    }

    /**
     * 停止绑定进程；重新核对创建身份，不使用强制杀死或进程树清理。
     * @param id 目标 PID
     * @param fingerprint 绑定时的进程身份
     * @throws Exception 身份不符或停止失败时抛出
     */
    public void stopProcess(String id, String fingerprint) throws Exception {
        if (id.equals(ManagementFactory.getRuntimeMXBean().getName().split(PROCESS_NAME_SEPARATOR)[0])) { throw new IllegalArgumentException(RUNTIME_MESSAGE_9); }
        Identity current = process(id);
        if (current == null) { return; }
        if (!fingerprint.equals(current.getFingerprint())) { throw new IllegalArgumentException(RUNTIME_MESSAGE_8); }
        RuntimeCommandRunner.Result result;
        if (WINDOWS) {
            // Recheck creation timestamp inside the same PowerShell command before stop.
            String stamp = fingerprint.substring(0, fingerprint.indexOf('|'));
            if (!stamp.matches(PROCESS_TIMESTAMP_PATTERN)) { throw new IllegalArgumentException(RUNTIME_MESSAGE_6); }
            String script = "$p=Get-CimInstance Win32_Process -Filter 'ProcessId=" + id + "';if($null -eq $p){exit 0};if($p.CreationDate.ToUniversalTime().ToString('o') -ne '" + stamp + "'){exit 4};Stop-Process -Id " + id + " -ErrorAction Stop";
            result = runner.run(Arrays.asList("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script), null, 6);
        } else { result = runner.run(Arrays.asList("kill", "-TERM", id), null, 5); }
        requireSuccess(result);
    }

    /**
     * 启动或优雅停止绑定容器，操作前重新核对完整身份。
     * @param id 完整容器 ID
     * @param fingerprint 容器创建身份
     * @param start 是否启动
     * @throws Exception 容器身份不符或 Docker 命令失败
     */
    public void controlContainer(String id, String fingerprint, boolean start) throws Exception {
        String hostname = System.getenv("HOSTNAME");
        if (!start && hostname != null && hostname.matches(CONTAINER_ID_PATTERN) && id.startsWith(hostname)) { throw new IllegalArgumentException(RUNTIME_MESSAGE_4); }
        Identity current = container(id);
        if (current == null) {
            if (!start) return;
            throw new IllegalArgumentException("容器已不存在");
        }
        if (!fingerprint.equals(current.getFingerprint())) { throw new IllegalArgumentException(RUNTIME_MESSAGE_3); }
        RuntimeCommandRunner.Result result = start
                ? runner.run(Arrays.asList("docker", "container", "start", id), null, 20)
                : runner.run(Arrays.asList("docker", "container", "stop", "--time", "10", id), null, 20);
        requireSuccess(result);
    }

    private void requirePid(String id) {
        if (id == null || !id.matches(PROCESS_ID_PATTERN) || Long.parseLong(id) <= 1 || Long.parseLong(id) > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("PID 必须为 2 至 2147483647 的整数");
        }
    }

    /**
     * 核验当前容器创建身份后获取最近 100 行输出；固定命令参数，不执行 shell。
     * @param id 已解析的完整容器 ID
     * @param fingerprint 已保存的创建身份
     * @return 合并的标准输出和标准错误日志
     * @throws Exception 容器身份变化、命令超时或日志超过安全上限时抛出
     */
    public String logs(String id, String fingerprint) throws Exception {
        Identity current = container(id);
        if (current == null || !fingerprint.equals(current.getFingerprint())) { throw new IllegalArgumentException(RUNTIME_MESSAGE_3); }
        RuntimeCommandRunner.Result result = runner.run(Arrays.asList("docker", "logs", "--tail", "100", "--timestamps", id), null, 6);
        requireSuccess(result);
        return result.getOutput();
    }

    /**
     * 通过固定参数列表读取指定时间窗口的容器日志，绝不拼接 Shell。
     * @param id 已解析完整容器 ID
     * @param fingerprint 已保存的创建身份
     * @param since 带时区起始时间
     * @param until 带时区结束时间
     * @return 该窗口日志；超出执行器 128 KiB 上限时显式失败
     * @throws Exception 容器身份变化、命令失败或输出超限时抛出
     */
    public String logs(String id, String fingerprint, String since, String until) throws Exception {
        Identity current = container(id);
        if (current == null || !fingerprint.equals(current.getFingerprint())) { throw new IllegalArgumentException(RUNTIME_MESSAGE_3); }
        String start = java.time.OffsetDateTime.parse(since).toInstant().toString();
        String end = java.time.OffsetDateTime.parse(until).toInstant().toString();
        try {
            RuntimeCommandRunner.Result result = runner.run(Arrays.asList("docker", "logs", "--timestamps", "--since", start,
                    "--until", end, id), null, 6);
            requireSuccess(result);
            return result.getOutput();
        } catch (IllegalStateException ex) {
            throw new IllegalStateException("容器日志读取失败、超时或输出超限，请缩小时间窗口后重试", ex);
        }
    }

    private void requireSuccess(RuntimeCommandRunner.Result result) {
        if (result.getExitCode() != 0) { throw new IllegalStateException(RUNTIME_MESSAGE_1); }
    }

    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 操作系统验证的运行实例身份
     */
    @Getter
    @AllArgsConstructor
    public static class Identity {
        private final String id;
        private final String fingerprint;
        private final String state;
        private final String health;
        private final String containerName;
        private final String managedProject;

        /**
         * 创建不含容器归属的进程或兼容实例快照。
         * @param id 原生实例标识
         * @param fingerprint 可验证创建身份
         * @param state 实例状态
         * @param health 健康检查状态
         */
        public Identity(String id, String fingerprint, String state, String health) {
            this(id, fingerprint, state, health, null, null);
        }
    }
}
