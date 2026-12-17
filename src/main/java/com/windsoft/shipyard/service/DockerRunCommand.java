package com.windsoft.shipyard.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 将单条 Docker 启动命令解析为独立的 CLI 参数
 */
public final class DockerRunCommand {
    private DockerRunCommand() { }

    // A POSIX TZ offset has the opposite sign and works without zoneinfo files.
    static final String DEFAULT_TIMEZONE_ENV = "TZ=UTC-8";

    private static final Set<String> VALUE_OPTIONS = new HashSet<>(Arrays.asList(
            "--name", "-p", "--publish", "-v", "--volume", "--mount", "-e", "--env", "--env-file",
            "--network", "--network-alias", "--ip", "--ip6", "--add-host", "--hostname", "-h", "--restart",
            "--entrypoint", "-w", "--workdir", "-u", "--user", "-m", "--memory", "--memory-swap", "--cpus",
            "--cpuset-cpus", "-c", "--cpu-shares", "--platform", "--expose", "--device", "--gpus", "--label", "-l",
            "--label-file", "--cap-add", "--cap-drop", "--security-opt", "--shm-size", "--tmpfs", "--ulimit",
            "--health-cmd", "--health-interval", "--health-timeout", "--health-retries", "--health-start-period",
            "--log-driver", "--log-opt", "--stop-signal", "--stop-timeout", "--group-add", "--dns", "--dns-search",
            "--volumes-from", "--pid", "--ipc", "--pids-limit", "--sysctl"));
    private static final Set<String> FLAG_OPTIONS = new HashSet<>(Arrays.asList(
            "--init", "--privileged", "--read-only", "--interactive", "--tty", "--publish-all", "--no-healthcheck",
            "--oom-kill-disable", "--sig-proxy", "-i", "-t", "-it", "-ti", "-P"));

    /**
     * 将一条 Docker run 命令拆解成镜像、镜像前参数和容器命令。
     * @param command 用户输入的单条命令
     * @return 可以直接编辑并重组的参数
     * @throws IllegalArgumentException 无法确定镜像位置或尝试改变平台托管参数
     */
    public static Options parse(String command) {
        List<String> words = split(command);
        int index = words.size() > 1 && "container".equals(words.get(1)) ? 2 : 1;
        if (words.size() <= index + 1 || !"docker".equals(words.get(0)) || !"run".equals(words.get(index))) {
            throw new IllegalArgumentException("请输入一条包含镜像的 docker run 命令");
        }
        List<String> flags = new ArrayList<>();
        for (index++; index < words.size(); index++) {
            String token = words.get(index);
            if ("--".equals(token)) { index++; break; }
            if (!token.startsWith("-")) break;
            if (Arrays.asList("-d", "--detach", "--detach=true", "--pull=never").contains(token)) continue;
            if ("-dit".equals(token) || "-dti".equals(token)) { flags.add("-it"); continue; }
            int equals = token.indexOf('=');
            String key = equals < 0 ? token : token.substring(0, equals);
            if (Arrays.asList("--rm", "--attach", "-a", "--cidfile", "--pull", "--detach").contains(key)) {
                throw new IllegalArgumentException("镜像启动由平台管理后台与容器保留选项，请移除 " + key);
            }
            if (equals >= 0 || FLAG_OPTIONS.contains(key)) {
                flags.add(token);
                continue;
            }
            if (VALUE_OPTIONS.contains(key) && index + 1 < words.size() && !"--".equals(words.get(index + 1))) {
                String value = words.get(++index);
                flags.add(key.startsWith("--") ? key + "=" + value : key);
                if (!key.startsWith("--")) flags.add(value);
                continue;
            }
            if (key.matches("-[pvemuhlw].+")) { flags.add(token); continue; }
            throw new IllegalArgumentException("无法映射 Docker 参数 " + key + "。带值的扩展选项可写为 --选项=值");
        }
        if (index >= words.size() || !words.get(index).matches("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,254}")) {
            throw new IllegalArgumentException("启动命令缺少有效的本地镜像引用");
        }
        return new Options(words.get(index), flags, new ArrayList<>(words.subList(index + 1, words.size())));
    }

    /** @author xiesong @date 2026-11-26 @description Docker 命令映射结果 */
    @lombok.Value
    public static class Options {
        String image;
        List<String> flags;
        List<String> args;
    }

    static void writeDefaultEnvironment(Path defaultsFile) throws IOException {
        Files.write(defaultsFile, (DEFAULT_TIMEZONE_ENV + "\n").getBytes(StandardCharsets.UTF_8));
    }

    static List<String> managedArguments(long configId, Path cidFile, Path defaultsFile) {
        // Later env files and explicit --env flags take precedence over this file.
        return new ArrayList<>(Arrays.asList("docker", "run", "--detach", "--pull=never",
                "--name=shipyard-service-" + configId, "--cidfile=" + cidFile, "--env-file=" + defaultsFile));
    }

    static List<String> arguments(String command, long configId, Path cidFile, Path defaultsFile) {
        List<String> words = split(command);
        int runIndex = words.size() > 1 && "container".equals(words.get(1)) ? 2 : 1;
        if (words.size() <= runIndex + 1 || !"docker".equals(words.get(0)) || !"run".equals(words.get(runIndex))) {
            throw new IllegalArgumentException("请输入一条 docker run 命令，并指定本地镜像");
        }
        List<String> args = managedArguments(configId, cidFile, defaultsFile);
        for (String word : words.subList(runIndex + 1, words.size())) {
            int equals = word.indexOf('=');
            String option = equals < 0 ? word : word.substring(0, equals);
            if (Arrays.asList("--rm", "--attach", "--cidfile", "--pull").contains(option)
                    || word.startsWith("-a") && !word.startsWith("--")
                    || word.startsWith("--detach=") && !word.equals("--detach=true")
                    || word.matches("-[ditqP]*d[ditqP]*=.*")) {
                throw new IllegalArgumentException("启动命令使用后台模式和本地镜像，且需要保留容器以便管理");
            }
            args.add(word);
        }
        return args;
    }

    private static List<String> split(String command) {
        if (command == null) throw new IllegalArgumentException("请输入启动命令");
        if (command.length() > 8192) throw new IllegalArgumentException("启动命令最多支持 8192 个字符");
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        char quote = 0;
        boolean started = false;
        String input = command.trim();
        for (int i = 0; i < input.length(); i++) {
            char current = input.charAt(i);
            if (current == 0) throw new IllegalArgumentException("启动命令包含无效字符");
            if (current == '\\' && quote != '\'' && i + 1 < input.length()) {
                char next = input.charAt(i + 1);
                if (quote == 0 && (next == '\r' || next == '\n')) {
                    if (next == '\r' && i + 2 < input.length() && input.charAt(i + 2) == '\n') i++;
                    i++;
                    continue;
                }
                if (next == '"' || next == '\\' || quote == 0 && (next == '\'' || next == ' ' || next == '\t')) {
                    word.append(next);
                    started = true;
                    i++;
                    continue;
                }
            }
            if (quote != 0) {
                if (current == quote) quote = 0;
                else word.append(current);
            } else if (current == '\'' || current == '"') {
                quote = current;
                started = true;
            } else if (current == ' ' || current == '\t') {
                if (started) words.add(word.toString());
                word.setLength(0);
                started = false;
            } else {
                if ("\r\n;&|<>`".indexOf(current) >= 0) {
                    throw new IllegalArgumentException("请提交单条启动命令，参数中的特殊字符请使用引号");
                }
                word.append(current);
                started = true;
            }
        }
        if (quote != 0) throw new IllegalArgumentException("启动命令的引号未闭合");
        if (started) words.add(word.toString());
        return words;
    }
}
