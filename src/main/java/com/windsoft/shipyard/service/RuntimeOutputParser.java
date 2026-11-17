package com.windsoft.shipyard.service;

import org.springframework.stereotype.Component;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 仅识别明确启动标记以避免把日志数字误当作进程或容器标识
 */
@Component
public class RuntimeOutputParser {
    private static final String CONTAINER_OUTPUT_PREFIX = "CONTAINER:";
    private static final Pattern PROCESS = Pattern.compile("(?im)^\\s*(?:SHIPYARD_PID|PID|PROCESS_ID|进程ID|进程号)\\s*[:=：]\\s*([1-9][0-9]{0,9})\\s*$");
    private static final Pattern CONTAINER = Pattern.compile("(?im)^\\s*(?:SHIPYARD_CONTAINER_ID|CONTAINER_ID|容器ID)\\s*[:=：]\\s*([a-f0-9]{12,64})\\s*$");
    private static final Pattern CONTAINER_NAME = Pattern.compile("(?im)^\\s*(?:SHIPYARD_CONTAINER_NAME|CONTAINER_NAME|容器名称|容器名)\\s*[:=：]\\s*([a-zA-Z0-9][a-zA-Z0-9_.-]{0,127})\\s*$");
    private static final Pattern DOCKER_ID = Pattern.compile("(?m)^([a-f0-9]{64})\\s*$");

    /**
     * 从输出解析唯一标识；多实例或不明确的输出不自动绑定。
     * @param output 启动脚本标准输出
     * @return type:id 或未能唯一识别时的空值
     */
    public String parse(String output) {
        if (output == null) { return null; }
        Set<String> containers = matches(CONTAINER, output, "CONTAINER:");
        containers.addAll(matches(DOCKER_ID, output, "CONTAINER:"));
        Matcher names = CONTAINER_NAME.matcher(output);
        while (names.find()) { containers.add(CONTAINER_OUTPUT_PREFIX + names.group(1)); }
        Set<String> processes = matches(PROCESS, output, "PROCESS:");
        if (!containers.isEmpty()) { return containers.size() == 1 && processes.isEmpty() ? containers.iterator().next() : null; }
        return processes.size() == 1 ? processes.iterator().next() : null;
    }

    private Set<String> matches(Pattern pattern, String output, String prefix) {
        Set<String> values = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(output);
        while (matcher.find()) { values.add(prefix + matcher.group(1).toLowerCase(java.util.Locale.ROOT)); }
        return values;
    }
}
