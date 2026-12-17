package com.windsoft.shipyard.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.WorkspacePathChange;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 为平台全托管项目标记源工作空间，并在导入展开时按本机根目录迁移受管路径
 */
public final class ProjectWorkspaceMigration {
    private static final String METADATA = "workspaceMigration";
    private static final String STRATEGY = "PLATFORM_MANAGED";
    private static final Pattern SECRET_NAME = Pattern.compile(".*(PASSWORD|PASSWD|PWD|SECRET|TOKEN|CREDENTIAL|PRIVATE_KEY|API_KEY).*");

    private ProjectWorkspaceMigration() { }

    /**
     * 在脱敏导出快照中标记全托管项目的源目录和可替换字段，不改变实际配置。
     * @param project 脱敏项目描述
     * @param settings 当前平台的 Java/Python 工作根目录
     * @param mapper 项目 JSON 转换器
     */
    public static void mark(Map<String, Object> project, ProjectConsoleSettings settings, ObjectMapper mapper) {
        ObjectNode snapshot = mapper.valueToTree(project);
        String runtime = snapshot.path("profile").path("runtime").asText();
        String source = normalizeRoot("JAVA".equals(runtime) ? settings.getJavaRoot() : settings.getPythonRoot());
        if (source == null || !managed(snapshot, source)) return;
        ObjectNode metadata = mapper.createObjectNode();
        metadata.put("version", 1);
        metadata.put("strategy", STRATEGY);
        metadata.put("runtime", runtime);
        metadata.put("sourceRoot", source);
        ArrayNode fields = metadata.putArray("paths");
        replacements(snapshot, source, source + "/__workspace_probe__", mapper).keySet().forEach(fields::add);
        project.put(METADATA, metadata);
    }

    /**
     * 校验导出路径标记并复制、迁移项目描述；旧包及非全托管项目不作替换。
     * @param project 已完成摘要验证的源项目描述
     * @param settings 目标平台工作根目录
     * @param mapper 项目 JSON 转换器
     * @param changes 实际修改的字段、原值与新值，敏感参数不进入记录
     * @return 用于导入落库的独立项目描述
     * @throws IllegalArgumentException 标记损坏或目标平台尚未配置可用工作目录
     */
    public static JsonNode resolve(JsonNode project, ProjectConsoleSettings settings, ObjectMapper mapper,
            List<WorkspacePathChange> changes) {
        ObjectNode resolved = project.deepCopy();
        if (!project.has(METADATA)) return resolved;
        JsonNode metadata = project.path(METADATA);
        String source = normalizeRoot(metadata.path("sourceRoot").asText());
        String runtime = project.path("profile").path("runtime").asText();
        if (!metadata.isObject() || !metadata.path("version").isIntegralNumber() || metadata.path("version").intValue() != 1
                || !STRATEGY.equals(metadata.path("strategy").asText()) || source == null
                || !runtime.equals(metadata.path("runtime").asText()) || !managed(project, source)) {
            throw new IllegalArgumentException("服务工作空间迁移标记无效，请从源平台重新导出");
        }
        Map<String, String> expected = replacements(project, source, source + "/__workspace_probe__", mapper);
        JsonNode fields = metadata.path("paths");
        Set<String> declared = new LinkedHashSet<>();
        if (!fields.isArray() || fields.size() > 203) throw new IllegalArgumentException("工作空间路径标记无效");
        for (JsonNode field : fields) {
            if (!field.isTextual() || !declared.add(field.textValue())) throw new IllegalArgumentException("工作空间路径标记重复或无效");
        }
        if (!declared.equals(expected.keySet())) throw new IllegalArgumentException("工作空间路径标记与服务配置不一致，请重新导出");
        String configured = "JAVA".equals(runtime) ? settings.getJavaRoot() : settings.getPythonRoot();
        String target = requireTarget(configured, runtime);
        for (Map.Entry<String, String> entry : replacements(project, source, target, mapper).entrySet()) {
            String pointer = entry.getKey();
            WorkspacePathChange change = new WorkspacePathChange();
            change.setField(pointer);
            change.setLabel(label(project, pointer));
            change.setFrom(project.at(pointer).textValue());
            change.setTo(entry.getValue());
            changes.add(change);
            int separator = pointer.lastIndexOf('/');
            ((ObjectNode) resolved.at(pointer.substring(0, separator))).put(pointer.substring(separator + 1), entry.getValue());
        }
        // Export on the target creates fresh source metadata; never persist a stale source-platform marker.
        resolved.remove(METADATA);
        return resolved;
    }

    private static String label(JsonNode project, String pointer) {
        if ("/deployPath".equals(pointer)) return "部署路径";
        if ("/workingDirectory".equals(pointer)) return "命令工作目录";
        if ("/command".equals(pointer)) return "启动命令";
        String[] segments = pointer.split("/");
        return "参数 " + project.path("profile").path("parameters").path(Integer.parseInt(segments[3])).path("name").asText()
                + ("defaultValue".equals(segments[4]) ? " 的默认值" : " 的值");
    }

    private static boolean managed(JsonNode project, String source) {
        String runtime = project.path("profile").path("runtime").asText();
        String script = project.path("profile").path("script").asText();
        boolean builtin = ("JAVA".equals(runtime) && "shipyard-java-start.sh".equals(script))
                || ("PYTHON".equals(runtime) && "shipyard-python-start.sh".equals(script));
        return builtin && "BACKEND".equals(project.path("compatibilityDeployType").asText())
                && (source + "/sources").equals(project.path("deployPath").asText().replace('\\', '/'));
    }

    private static Map<String, String> replacements(JsonNode project, String source, String target, ObjectMapper mapper) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String name : Arrays.asList("deployPath", "workingDirectory", "command")) {
            JsonNode value = project.path(name);
            if (!value.isTextual()) continue;
            String rewritten = "command".equals(name) ? command(value.textValue(), source, target) : path(value.textValue(), source, target);
            if (!rewritten.equals(value.textValue())) result.put("/" + name, rewritten);
        }
        JsonNode parameters = project.path("profile").path("parameters");
        if (!parameters.isArray() || parameters.size() > 100) throw new IllegalArgumentException("工作空间参数定义无效");
        for (int i = 0; i < parameters.size(); i++) {
            JsonNode parameter = parameters.get(i);
            if (!parameter.isObject()) throw new IllegalArgumentException("工作空间参数定义无效");
            if (parameter.path("secret").asBoolean() || SECRET_NAME.matcher(parameter.path("name").asText()).matches()) continue;
            for (String name : Arrays.asList("defaultValue", "value")) {
                JsonNode value = parameter.path(name);
                if (!value.isTextual()) continue;
                String rewritten = parameter(value.textValue(), source, target, mapper);
                if (!rewritten.equals(value.textValue())) result.put("/profile/parameters/" + i + "/" + name, rewritten);
            }
        }
        return result;
    }

    static String parameter(String value, String source, String target, ObjectMapper mapper) {
        String trimmed = value.trim();
        if (trimmed.startsWith("[") || trimmed.startsWith("{") || trimmed.startsWith("\"")) {
            try {
                JsonNode json = mapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value);
                JsonNode rewritten = jsonPaths(json, source, target, mapper);
                return json.equals(rewritten) ? value : mapper.writeValueAsString(rewritten);
            } catch (JsonProcessingException ignored) {
                // Text parameters need not be JSON; only explicit absolute path prefixes are eligible.
            }
        }
        return path(value, source, target);
    }

    private static JsonNode jsonPaths(JsonNode value, String source, String target, ObjectMapper mapper) {
        if (value.isTextual()) return mapper.getNodeFactory().textNode(path(value.textValue(), source, target));
        if (value.isArray()) {
            ArrayNode result = mapper.createArrayNode();
            for (JsonNode child : value) result.add(jsonPaths(child, source, target, mapper));
            return result;
        }
        if (value.isObject()) {
            ObjectNode result = mapper.createObjectNode();
            value.fields().forEachRemaining(entry -> result.set(entry.getKey(), jsonPaths(entry.getValue(), source, target, mapper)));
            return result;
        }
        return value;
    }

    static String path(String value, String source, String target) {
        String normalized = value.replace('\\', '/');
        if (!normalized.equals(source) && !normalized.startsWith(source + "/") && !normalized.startsWith(source + ":")) return value;
        // A bind mount's destination and mode belong to the container, not the platform workspace.
        int colon = normalized.indexOf(':', source.length());
        String host = colon < 0 ? normalized : normalized.substring(0, colon);
        for (String part : host.split("/")) if ("..".equals(part) || ".".equals(part)) return value;
        return target + host.substring(source.length()) + (colon < 0 ? "" : value.substring(colon));
    }

    static String command(String value, String source, String target) {
        List<String> variants = new ArrayList<>();
        variants.add(source);
        if (source.matches("^[A-Za-z]:/.*")) variants.add(source.replace('/', '\\'));
        String result = value;
        for (String variant : variants) {
            Pattern pattern = Pattern.compile("(?<![A-Za-z0-9_./\\\\:-])" + Pattern.quote(variant) + "(?=$|[/\\\\\\s'\";:)\\]])");
            result = pattern.matcher(result).replaceAll(Matcher.quoteReplacement(target));
        }
        return result;
    }

    private static String normalizeRoot(String value) {
        if (value == null || value.isEmpty()) return null;
        String result = value.replace('\\', '/');
        while (result.endsWith("/")) result = result.substring(0, result.length() - 1);
        if ((!result.startsWith("/") && !result.matches("^[A-Za-z]:/.*")) || result.contains("//")
                || result.isEmpty() || result.matches("^[A-Za-z]:$")) return null;
        for (String part : result.split("/")) if ("..".equals(part) || ".".equals(part)) return null;
        return result;
    }

    private static String requireTarget(String value, String runtime) {
        String normalized = normalizeRoot(value);
        if (normalized != null) {
            try {
                Path root = Paths.get(value).toAbsolutePath().normalize();
                if (root.getParent() != null && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) && root.toRealPath().equals(root)) return normalized;
            } catch (IOException | java.nio.file.InvalidPathException ignored) {
                // Report actionable platform setup guidance before any import writes.
            }
        }
        throw new IllegalArgumentException("请先在目标平台的环境准备中配置已有的 " + runtime + " 工作目录，再导入全托管服务");
    }
}
