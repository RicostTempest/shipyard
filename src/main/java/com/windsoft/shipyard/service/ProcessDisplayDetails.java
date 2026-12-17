package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.SystemProcess;
import oshi.software.os.OSProcess;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 提取进程应用入口和白名单启动摘要，不向浏览器输出原始命令行或环境变量
 */
final class ProcessDisplayDetails {
    private static final int MAX_TEXT = 2048;
    private ProcessDisplayDetails() { }

    static void enrich(SystemProcess item, OSProcess process) {
        item.setExecutablePath(read(process::getPath));
        item.setWorkingDirectory(read(process::getCurrentWorkingDirectory));
        String executable = fileName(item.getName());
        String kind = executable.toLowerCase(Locale.ROOT).replaceFirst("\\.exe$", "");
        item.setApplicationName(executable);
        boolean javaRuntime = "java".equals(kind) || "javaw".equals(kind);
        boolean scriptRuntime = kind.matches("python(?:[0-9.]+)?") || "node".equals(kind) || "nodejs".equals(kind);
        if (!javaRuntime && !scriptRuntime) {
            item.setCommandSummary(clean(executable));
            return;
        }
        List<String> args;
        try { args = process.getArguments(); } catch (RuntimeException ignored) { args = Collections.emptyList(); }
        if (args == null) { args = Collections.emptyList(); }
        List<String> summary = new ArrayList<>();
        summary.add(executable);
        int entry = -1;
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            if (javaRuntime) {
                boolean entryOption = "-jar".equals(arg) || "-m".equals(arg) || "--module".equals(arg);
                if (entryOption && i + 1 < args.size()) {
                    String target = "-jar".equals(arg) ? fileName(args.get(i + 1)) : clean(args.get(i + 1));
                    item.setApplicationName(target); summary.add(arg); summary.add(target); entry = i + 1; break;
                }
                if ("-cp".equals(arg) || "-classpath".equals(arg) || "--class-path".equals(arg)
                        || "-p".equals(arg) || "--module-path".equals(arg) || "--add-opens".equals(arg)
                        || "--add-exports".equals(arg) || "--add-reads".equals(arg)) { i++; continue; }
                if (!arg.startsWith("-") && arg.matches("[A-Za-z_$][\\w$]*(\\.[A-Za-z_$][\\w$]*)+")) {
                    item.setApplicationName(clean(arg)); summary.add(clean(arg)); entry = i; break;
                }
            } else {
                if ("-m".equals(arg) && kind.startsWith("python") && i + 1 < args.size()) {
                    String module = args.get(i + 1);
                    if (module.matches("[A-Za-z_][\\w.]*")) { item.setApplicationName(module); summary.add("-m"); summary.add(module); entry = i + 1;
                        if ("uvicorn".equals(module) && i + 2 < args.size() && args.get(i + 2).matches("[A-Za-z_][\\w.]*:[A-Za-z_][\\w.]*")) {
                            item.setApplicationName(module + " " + args.get(i + 2)); summary.add(args.get(i + 2)); entry++;
                        } }
                    break;
                }
                if ("-c".equals(arg) || "-e".equals(arg) || "--eval".equals(arg) || "--print".equals(arg)) { break; }
                if ("-r".equals(arg) || "--require".equals(arg) || "--import".equals(arg)
                        || "--loader".equals(arg) || "-X".equals(arg) || "-W".equals(arg)) { i++; continue; }
                if (!arg.startsWith("-")) {
                    if (arg.matches("(?i).*\\.(py|pyw|js|cjs|mjs|ts)")) {
                        String script = fileName(arg); item.setApplicationName(script); summary.add(script); entry = i;
                    }
                    break;
                }
            }
        }
        if (entry >= 0) { appendSafeOptions(summary, args, entry + 1); }
        item.setCommandSummary(clean(String.join(" ", summary)));
    }

    static boolean matches(SystemProcess item, String query) {
        String text = item.getName() + " " + item.getApplicationName() + " " + item.getCommandSummary() + " "
                + item.getExecutablePath() + " " + item.getWorkingDirectory() + " " + item.getPid() + " "
                + item.getParentPid() + " " + item.getUser();
        return text.toLowerCase(Locale.ROOT).contains(query);
    }

    private static void appendSafeOptions(List<String> summary, List<String> args, int start) {
        for (int i = start; i < args.size(); i++) {
            String arg = args.get(i);
            int equal = arg.indexOf('=');
            String key = equal >= 0 ? arg.substring(0, equal) : arg;
            if (!"--server.port".equals(key) && !"--port".equals(key) && !"--host".equals(key)
                    && !"--spring.application.name".equals(key) && !"--spring.profiles.active".equals(key)) { continue; }
            String value = equal >= 0 ? arg.substring(equal + 1) : i + 1 < args.size() ? args.get(++i) : "";
            if (value.length() > 100 || !value.matches("[\\w.,:\\[\\]-]+")) { continue; }
            summary.add(key + "=" + value);
        }
    }

    private static String read(Supplier<String> source) {
        try { return clean(source.get()); } catch (RuntimeException ignored) { return ""; }
    }
    private static String fileName(String value) {
        String path = clean(value).replace('\\', '/');
        return path.substring(path.lastIndexOf('/') + 1);
    }
    private static String clean(String value) {
        if (value == null) { return ""; }
        String clean = value.replaceAll("[\\p{Cntrl}]", " ").trim();
        return clean.length() > MAX_TEXT ? clean.substring(0, MAX_TEXT) : clean;
    }
}
