package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.NacosModels.*;
import com.windsoft.shipyard.service.NacosSourceStore.Source;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.ScalarEvent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-25
 * @description 维护 Nacos 源并调用兼容 v1 接口浏览和发布配置
 */
@Service
public class NacosConfigService {
    private static final String LOGIN = "/v1/auth/login";
    private static final String NAMESPACES = "/v1/console/namespaces";
    private static final String CONFIGS = "/v1/cs/configs";
    private static final int PAGE_SIZE = 20;
    private static final int MAX_CONTENT_BYTES = 1024 * 1024;
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final String[] METADATA = {"appName", "desc", "use", "effect", "schema", "configTags"};
    private final NacosSourceStore sources;
    private final ObjectMapper mapper;
    private final Object publishLock = new Object();

    NacosConfigService(NacosSourceStore sources, ObjectMapper mapper) {
        this.sources = sources;
        this.mapper = mapper;
    }

    /**
     * 查询已保存的源。
     * @return 不含密码的源摘要
     */
    public List<SourceView> list() {
        return sources.read().values().stream().map(Source::view).collect(Collectors.toList());
    }

    /**
     * 验证连通性和命名空间访问权限，不保存输入。
     * @param id 编辑中的源标识，新增时为空
     * @param input 连接设置
     * @return 可见命名空间列表
     */
    public List<Namespace> test(String id, SourceInput input) {
        return readNamespaces(source(id, input));
    }

    /**
     * 验证并保存新增或修改的源。
     * @param id 编辑中的源标识，新增时为空
     * @param input 连接设置
     * @return 保存后的无密码摘要
     */
    public SourceView save(String id, SourceInput input) {
        Source source = source(id, input);
        readNamespaces(source);
        sources.save(source, id == null);
        return source.view();
    }

    /**
     * 移除本地连接设置。
     * @param id 源标识
     */
    public void remove(String id) {
        sources.remove(id);
    }

    /**
     * 读取一个源的命名空间。
     * @param id 源标识
     * @return 命名空间列表
     */
    public List<Namespace> namespaces(String id) {
        return readNamespaces(requireSource(id));
    }

    /**
     * 按命名空间、Data ID 和 Group 分页查询配置摘要。
     * @param id 源标识
     * @param namespace 命名空间 ID，空字符串代表 public
     * @param dataId Data ID 搜索词，默认匹配任意位置，支持显式 * 通配符
     * @param group Group 搜索词
     * @param page 页码，从 1 开始
     * @return 不包含配置正文的搜索结果
     * @throws IllegalArgumentException 页码或搜索条件无效
     * @throws ResponseStatusException 远端查询失败或响应格式不受支持
     */
    public ConfigPage configs(String id, String namespace, String dataId, String group, int page) {
        if (page < 1 || page > 100000) {
            throw new IllegalArgumentException("页码超出范围");
        }
        String dataIdPattern = identifier(dataId, "Data ID", true);
        if (!dataIdPattern.isEmpty() && dataIdPattern.indexOf('*') < 0) {
            dataIdPattern = "*" + dataIdPattern + "*";
        }
        Map<String, String> query = params("search", "blur", "tenant", identifier(namespace, "命名空间", true),
                "dataId", dataIdPattern, "group", identifier(group, "Group", true),
                "pageNo", String.valueOf(page), "pageSize", String.valueOf(PAGE_SIZE));
        Source source = requireSource(id);
        JsonNode result = parse(request(source, CONFIGS, query, null, login(source), false));
        if (!result.path("pageItems").isArray() || !result.path("totalCount").canConvertToInt()) {
            throw upstream("Nacos 返回的配置列表格式不受支持");
        }
        List<ConfigSummary> items = new ArrayList<>();
        for (JsonNode item : result.path("pageItems")) {
            items.add(new ConfigSummary(text(item, "dataId"), text(item, "group"), text(item, "type"), text(item, "appName")));
        }
        return new ConfigPage(items, result.path("totalCount").asInt());
    }

    /**
     * 读取配置正文与编辑版本。
     * @param id 源标识
     * @param namespace 命名空间 ID
     * @param dataId 配置 Data ID
     * @param group 配置分组
     * @return 配置正文、格式与版本
     * @throws ResponseStatusException 配置不存在或远端读取失败
     */
    public ConfigDetail detail(String id, String namespace, String dataId, String group) {
        Map<String, String> key = key(namespace, dataId, group);
        Source source = requireSource(id);
        JsonNode record = lookup(source, login(source), key);
        if (record == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nacos 配置不存在");
        }
        return new ConfigDetail(text(record, "content"), text(record, "type"), revision(source, record));
    }

    /**
     * 创建配置或按读取时的版本编辑配置。同一 Shipyard 进程内串行校验和发布。
     * @param id 源标识
     * @param input 配置内容、主键及编辑版本
     * @throws IllegalArgumentException 配置字段、大小或 YAML 格式无效
     * @throws ResponseStatusException 新增配置已存在、所编辑配置已变化或发布失败
     */
    public void publish(String id, PublishInput input) {
        Map<String, String> data = key(input.getNamespace(), input.getDataId(), input.getGroup());
        String type = identifier(input.getType(), "配置格式", false);
        String content = input.getContent();
        if (content == null || content.trim().isEmpty() || content.getBytes(StandardCharsets.UTF_8).length > MAX_CONTENT_BYTES) {
            throw new IllegalArgumentException("配置内容不能为空，且不得超过 1 MiB");
        }
        if ("yaml".equalsIgnoreCase(type) || "yml".equalsIgnoreCase(type)) {
            validateYaml(content);
        }
        String expected = input.getRevision();
        synchronized (publishLock) {
            Source source = requireSource(id);
            String token = login(source);
            JsonNode record = lookup(source, token, data);
            if (expected == null ? record != null : record == null || !expected.equals(revision(source, record))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, expected == null
                        ? "该命名空间和分组中已存在同名配置，请打开原配置编辑"
                        : "此配置已变化，请重新读取后再编辑");
            }
            data.put("type", type);
            data.put("content", content);
            if (record != null) {
                for (String field : METADATA) {
                    data.put("configTags".equals(field) ? "config_tags" : field, text(record, field));
                }
            }
            String result = request(source, CONFIGS, null, data, token, false);
            if (!"true".equals(result.trim())) {
                throw upstream("Nacos 未确认发布，请刷新列表核对配置状态");
            }
        }
    }

    private static void validateYaml(String content) {
        try {
            // 只读取语法事件，不构造对象，也不展开锚点引用。
            Iterator<Event> events = new Yaml().parse(new StringReader(content)).iterator();
            while (events.hasNext()) {
                if (!events.next().is(Event.ID.DocumentStart)) {
                    continue;
                }
                Event root = events.next();
                if (root.is(Event.ID.MappingStart) || root.is(Event.ID.SequenceStart)) {
                    continue;
                }
                if (root instanceof ScalarEvent) {
                    ScalarEvent scalar = (ScalarEvent) root;
                    if (scalar.isPlain() && scalar.getValue().isEmpty() && scalar.getTag() == null) {
                        continue;
                    }
                }
                throw yamlError(root.getStartMark(), "配置须使用键值对或列表，说明文字请以 # 开头");
            }
        } catch (MarkedYAMLException failure) {
            Mark mark = failure.getProblemMark();
            if ("while scanning a simple key".equals(failure.getContext())) {
                mark = failure.getContextMark();
            }
            throw yamlError(mark, "请检查缩进、键值写法，说明文字请以 # 开头");
        } catch (YAMLException failure) {
            throw yamlError(null, "请检查配置中是否有无效字符");
        }
    }

    private static IllegalArgumentException yamlError(Mark mark, String hint) {
        String location = mark == null ? "" : "（第 " + (mark.getLine() + 1) + " 行，第 " + (mark.getColumn() + 1) + " 列）";
        return new IllegalArgumentException("YAML 格式无效" + location + "。" + hint);
    }

    private List<Namespace> readNamespaces(Source source) {
        JsonNode root = parse(request(source, NAMESPACES, null, null, login(source), false));
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            throw upstream("Nacos 返回的命名空间格式不受支持");
        }
        List<Namespace> result = new ArrayList<>();
        for (JsonNode entry : data) {
            result.add(new Namespace(text(entry, "namespace"), text(entry, "namespaceShowName")));
        }
        return result;
    }

    private JsonNode lookup(Source source, String token, Map<String, String> key) {
        Map<String, String> query = new LinkedHashMap<>(key);
        query.put("show", "all");
        String result = request(source, CONFIGS, query, null, token, true);
        if (result == null || result.trim().isEmpty() || "null".equals(result.trim())) {
            return null;
        }
        JsonNode record = parse(result);
        if (!record.path("content").isTextual() || !key.get("dataId").equals(text(record, "dataId"))
                || !key.get("group").equals(text(record, "group"))) {
            throw upstream("Nacos 返回的配置详情格式不受支持");
        }
        return record;
    }

    private Source source(String id, SourceInput input) {
        Source previous = id == null ? null : requireSource(id);
        Source source = new Source();
        source.id = id == null ? UUID.randomUUID().toString() : id;
        source.name = required(input.getName(), "源名称", 80);
        source.address = normalizeAddress(input.getAddress());
        source.username = required(input.getUsername(), "Nacos 账号", 128);
        source.password = input.getPassword();
        if ((source.password == null || source.password.isEmpty()) && previous != null
                && previous.address.equals(source.address) && previous.username.equals(source.username)) {
            source.password = previous.password;
        }
        if (source.password == null || source.password.isEmpty() || source.password.length() > 512) {
            throw new IllegalArgumentException("请填写 Nacos 密码，修改地址或账号时需要重新输入");
        }
        return source;
    }

    private Source requireSource(String id) {
        Source source = sources.read().get(id);
        if (source == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nacos 源不存在或已移除");
        }
        return source;
    }

    private static String normalizeAddress(String value) {
        String address = required(value, "Nacos 地址", 512);
        URI uri;
        try {
            uri = URI.create(address.contains("://") ? address : "http://" + address);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("请输入合法的 Nacos HTTP(S) 地址与上下文路径");
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath();
        if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !path.matches("(?:/[-A-Za-z0-9_]+)*/?")) {
            throw new IllegalArgumentException("请输入合法的 Nacos HTTP(S) 地址与上下文路径");
        }
        path = path.replaceFirst("/$", "");
        return scheme + "://" + uri.getRawAuthority().toLowerCase(Locale.ROOT) + (path.isEmpty() ? "/nacos" : path);
    }

    private String login(Source source) {
        JsonNode result = parse(request(source, LOGIN, null,
                params("username", source.username, "password", source.password), null, false));
        String token = text(result, "accessToken");
        if (token.isEmpty() || token.length() > 8192) {
            throw upstream("Nacos 未返回登录凭据，请检查账号和服务端接口版本");
        }
        return token;
    }

    private String request(Source source, String path, Map<String, String> query, Map<String, String> form,
            String token, boolean allowMissing) {
        HttpURLConnection connection = null;
        try {
            URI base = URI.create(source.address);
            for (InetAddress address : InetAddress.getAllByName(base.getHost())) {
                if (address.isLinkLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) {
                    throw new IllegalArgumentException("Nacos 地址不能指向链路本地、未指定或组播地址");
                }
            }
            Map<String, String> parameters = query == null ? new LinkedHashMap<>() : new LinkedHashMap<>(query);
            if (token != null) {
                parameters.put("accessToken", token);
            }
            String url = source.address + path + (parameters.isEmpty() ? "" : "?" + encode(parameters));
            connection = (HttpURLConnection) URI.create(url).toURL().openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(5000);
            connection.setUseCaches(false);
            if (form != null) {
                byte[] body = encode(form).getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
            }
            int status = connection.getResponseCode();
            if (status == 404 && allowMissing) {
                return null;
            }
            if (status == 401 || status == 403) {
                String stage = LOGIN.equals(path) ? "登录" : NAMESPACES.equals(path) ? "命名空间读取" : "配置访问";
                String action = LOGIN.equals(path) ? "请核对地址、账号和密码" : "请核对该账号的资源权限或访问策略";
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Nacos " + stage + "被拒绝（HTTP " + status + "），" + action);
            }
            if (status == 400) {
                throw new IllegalArgumentException("Nacos 拒绝了请求，请检查配置标识、格式和大小限制");
            }
            if (status != 200) {
                throw upstream("Nacos 接口返回 HTTP " + status + "，请检查连接地址、上下文路径和接口版本");
            }
            return readBody(connection);
        } catch (IOException failure) {
            throw upstream("无法完成 Nacos 请求，请检查服务端网络与地址，发布超时后请先刷新核对结果");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readBody(HttpURLConnection connection) throws IOException {
        if (connection.getContentLengthLong() > MAX_RESPONSE_BYTES) {
            throw upstream("Nacos 响应超过大小限制，请缩小搜索范围");
        }
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (output.size() + read > MAX_RESPONSE_BYTES) {
                    throw upstream("Nacos 响应超过大小限制，请缩小搜索范围");
                }
                output.write(buffer, 0, read);
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private JsonNode parse(String result) {
        try {
            JsonNode json = mapper.readTree(result);
            if (json != null && json.isObject()) {
                return json;
            }
        } catch (IOException ignored) {
            // 上游正文可能包含配置内容或令牌，不向日志和浏览器传播。
        }
        throw upstream("Nacos 未返回预期的 JSON，请检查地址和接口版本");
    }

    private static String revision(Source source, JsonNode record) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(source.address.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(source.username.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(digest.digest(record.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 不可用", failure);
        }
    }

    private static Map<String, String> key(String namespace, String dataId, String group) {
        return params("tenant", identifier(namespace, "命名空间", true), "dataId", identifier(dataId, "Data ID", false),
                "group", identifier(group, "Group", false));
    }

    private static String identifier(String value, String label, boolean optional) {
        String result = value == null ? "" : value.trim();
        if ((!optional && result.isEmpty()) || result.length() > 255 || result.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(label + " 无效");
        }
        return result;
    }

    private static String required(String value, String label, int maxLength) {
        String result = value == null ? "" : value.trim();
        if (result.isEmpty() || result.length() > maxLength || result.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(label + " 不能为空或超过 " + maxLength + " 字符");
        }
        return result;
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    private static Map<String, String> params(String... pairs) {
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            values.put(pairs[i], pairs[i + 1]);
        }
        return values;
    }

    private static String encode(Map<String, String> values) throws IOException {
        List<String> encoded = new ArrayList<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            encoded.add(URLEncoder.encode(entry.getKey(), "UTF-8") + "=" + URLEncoder.encode(entry.getValue(), "UTF-8"));
        }
        return String.join("&", encoded);
    }

    private static ResponseStatusException upstream(String message) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, message);
    }
}
