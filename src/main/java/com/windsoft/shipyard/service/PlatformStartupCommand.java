package com.windsoft.shipyard.service;

import com.windsoft.shipyard.entity.DeployConfig;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 平台自更新启动命令的校验、系统执行器选择与旧脚本配置兼容
 */
public final class PlatformStartupCommand {
    private static final boolean WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win");

    private PlatformStartupCommand() { }

    /**
     * 读取完整启动命令；旧版 DIRECT 脚本配置保留原有应用名及 JAR 参数。
     * @param config 平台内部部署配置
     * @param artifactName 上传的 JAR 文件名
     * @return 可直接交给系统 Shell 的完整命令，不修改已有持久化配置
     * @throws IllegalArgumentException 命令为空或包含控制字符
     */
    public static String resolve(DeployConfig config, String artifactName) {
        String command = config.getCommand();
        if (DeployConfig.CommandExecutor.DIRECT.getCode().equals(config.getCommandExecutor())
                && isLegacyScriptPath(command)) {
            return fromLegacyScript(command, artifactName, config.getDeployPath());
        }
        validate(command);
        return command;
    }

    /**
     * 校验单行 Shell 命令，允许参数、引号和显式 Shell 运算符。
     * @param command 管理员填写的完整命令
     * @throws IllegalArgumentException 命令为空或包含控制字符
     */
    public static void validate(String command) {
        if (command == null || command.trim().isEmpty()) {
            throw new IllegalArgumentException("启动命令不能为空");
        }
        for (int i = 0; i < command.length(); i++) {
            if (Character.isISOControl(command.charAt(i))) {
                throw new IllegalArgumentException("启动命令必须为单行，不能包含控制字符");
            }
        }
    }

    /**
     * 判断首次启动快照是否仍是旧版绝对脚本路径。
     * @param value 首次配置保存的字段值
     * @return 未带 Shell 引号的绝对脚本路径返回 true
     */
    public static boolean isLegacyScriptPath(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        String lower = value.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".sh") || lower.endsWith(".cmd") || lower.endsWith(".bat") || lower.endsWith(".ps1"))) return false;
        try {
            return Paths.get(value).isAbsolute();
        } catch (InvalidPathException ex) {
            return false;
        }
    }

    /**
     * 把旧脚本文件路径转换为等效命令，保持原有的两个位置参数。
     * @param script 旧版脚本绝对路径
     * @param artifactName 平台包文件名
     * @param uploadDirectory 平台包上传目录
     * @return 使用当前操作系统引用规则的完整命令
     * @throws IllegalArgumentException 路径或转换后命令无效
     */
    public static String fromLegacyScript(String script, String artifactName, String uploadDirectory) {
        Path scriptPath = Paths.get(script).toAbsolutePath().normalize();
        String application = artifactName.toLowerCase(Locale.ROOT).endsWith(".jar")
                ? artifactName.substring(0, artifactName.length() - 4) : artifactName;
        String jar = Paths.get(uploadDirectory).resolve(artifactName).toAbsolutePath().normalize().toString();
        String prefix = WINDOWS
                ? (script.toLowerCase(Locale.ROOT).endsWith(".ps1")
                    ? "powershell.exe -NoProfile -ExecutionPolicy Bypass -File " : "call ")
                : "sh ";
        String command = prefix + quote(scriptPath.toString()) + " " + quote(application) + " " + quote(jar);
        validate(command);
        return command;
    }

    static List<String> shellCommand(String command, boolean windows) {
        validate(command);
        return windows ? Arrays.asList("cmd.exe", "/d", "/s", "/c", command)
                : Arrays.asList("/bin/sh", "-c", command);
    }

    private static String quote(String value) {
        return WINDOWS ? "\"" + value.replace("\"", "\"\"") + "\""
                : "'" + value.replace("'", "'\"'\"'") + "'";
    }
}
