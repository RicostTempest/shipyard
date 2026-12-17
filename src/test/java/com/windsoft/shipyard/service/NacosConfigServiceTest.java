package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.windsoft.shipyard.dto.NacosModels.ConfigDetail;
import com.windsoft.shipyard.dto.NacosModels.PublishInput;
import com.windsoft.shipyard.dto.NacosModels.SourceInput;
import com.windsoft.shipyard.dto.NacosModels.SourceView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.util.StreamUtils;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-25
 * @description 验证 Nacos 凭据持久化、配置新增及版本冲突保护
 */
class NacosConfigServiceTest {
    private static final String PASSWORD = "fixture +&密码";
    private static final String CONFIG = "server.yaml";
    private static final String GROUP = "DEFAULT_GROUP";
    @TempDir
    Path data;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> remoteContent = new AtomicReference<>();
    private final AtomicInteger publishes = new AtomicInteger();
    private final AtomicReference<Map<String, String>> searchQuery = new AtomicReference<>();
    private volatile boolean namespaceAuthorized = true;
    private HttpServer server;
    private NacosConfigService service;

    @BeforeEach
    void startNacos() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nacos/v1/auth/login", exchange -> {
            Map<String, String> form = requestForm(exchange);
            boolean valid = "tester".equals(form.get("username")) && PASSWORD.equals(form.get("password"));
            respond(exchange, valid ? 200 : 403, valid ? "{\"accessToken\":\"test-token\"}" : "denied");
        });
        server.createContext("/nacos/v1/console/namespaces", exchange -> {
            boolean valid = hasToken(exchange) && namespaceAuthorized;
            respond(exchange, valid ? 200 : 403, "{\"data\":[{\"namespace\":\"\",\"namespaceShowName\":\"public\"}]}");
        });
        server.createContext("/nacos/v1/cs/configs", this::configRequest);
        server.start();
        service = service();
    }

    @AfterEach
    void stopNacos() {
        server.stop(0);
    }

    @Test
    void savesMultipleSourcesWithoutExposingCredentialsAndRestoresAfterRestart() throws IOException {
        SourceInput input = connection();
        assertEquals("public", service.test(null, input).get(0).getName());
        assertTrue(service.list().isEmpty());
        SourceView first = service.save(null, input);
        input.setName("二号源");
        SourceView second = service.save(null, input);
        assertNotEquals(first.getId(), second.getId());
        assertFalse(mapper.writeValueAsString(first).contains("password"));
        assertFalse(new String(Files.readAllBytes(data.resolve("sources.enc")), StandardCharsets.UTF_8).contains(PASSWORD));

        NacosConfigService restarted = service();
        assertEquals(2, restarted.list().size());
        assertEquals("public", restarted.namespaces(first.getId()).get(0).getName());
        input.setAddress(first.getAddress() + "-new");
        input.setPassword("");
        assertThrows(IllegalArgumentException.class, () -> restarted.save(first.getId(), input));
        restarted.remove(second.getId());
        assertEquals(first.getId(), restarted.list().get(0).getId());
    }

    @Test
    void distinguishesDeniedLoginFromDeniedNamespaceRead() {
        SourceInput invalid = connection();
        invalid.setPassword("wrong");
        ResponseStatusException login = assertThrows(ResponseStatusException.class, () -> service.test(null, invalid));
        assertEquals(HttpStatus.FORBIDDEN, login.getStatus());
        assertTrue(login.getReason().contains("登录被拒绝（HTTP 403）"));

        namespaceAuthorized = false;
        ResponseStatusException namespace = assertThrows(ResponseStatusException.class, () -> service.test(null, connection()));
        assertEquals(HttpStatus.FORBIDDEN, namespace.getStatus());
        assertTrue(namespace.getReason().contains("命名空间读取被拒绝（HTTP 403）"));
        assertTrue(service.list().isEmpty());
    }

    @Test
    void searchesDataIdsBySubstringAndPreservesExplicitPatterns() {
        String id = service.save(null, connection()).getId();

        service.configs(id, "test-namespace", "  erve  ", GROUP, 2);
        Map<String, String> query = searchQuery.get();
        assertEquals("*erve*", query.get("dataId"));
        assertEquals("test-namespace", query.get("tenant"));
        assertEquals(GROUP, query.get("group"));
        assertEquals("2", query.get("pageNo"));
        assertEquals("20", query.get("pageSize"));

        service.configs(id, "", "server*", GROUP, 1);
        assertEquals("server*", searchQuery.get().get("dataId"));
        service.configs(id, "", "*server*", GROUP, 1);
        assertEquals("*server*", searchQuery.get().get("dataId"));
        service.configs(id, "", "  ", GROUP, 1);
        assertEquals("", searchQuery.get().get("dataId"));
    }

    @Test
    void publishesNewAndEditedContentWithoutOverwritingNewerOrExistingConfigs() {
        String id = service.save(null, connection()).getId();
        assertEquals(0, service.configs(id, "", "server", GROUP, 1).getTotal());
        PublishInput input = new PublishInput();
        input.setDataId(CONFIG);
        input.setGroup(GROUP);
        input.setType("yaml");
        input.setContent("# 测试\nserver:\n  value: '+&'\n");
        service.publish(id, input);
        assertEquals(input.getContent(), remoteContent.get());
        assertEquals(CONFIG, service.configs(id, "", "server", GROUP, 1).getItems().get(0).getDataId());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, () -> service.publish(id, input)).getStatus());

        ConfigDetail previous = service.detail(id, "", CONFIG, GROUP);
        assertEquals(input.getContent(), previous.getContent());
        input.setRevision(previous.getRevision());
        input.setContent("server:\n  value: changed\n");
        service.publish(id, input);
        assertEquals(input.getContent(), remoteContent.get());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, () -> service.publish(id, input)).getStatus());
        assertEquals(2, publishes.get());
    }

    @Test
    void rejectsUncommentedYamlTextWithoutOverwritingTheNacosConfig() {
        String id = service.save(null, connection()).getId();
        PublishInput input = new PublishInput();
        input.setDataId(CONFIG);
        input.setGroup(GROUP);
        input.setType("yaml");
        String valid = "##\r\n##\r\n# test\r\nserver:\r\n  host: ${HOST:localhost}\r\n"
                + "  notes: |\r\n    ##\r\n    test\r\n---\r\nserver:\r\n  port: 8080\r\n";
        input.setContent(valid);
        service.publish(id, input);
        input.setRevision(service.detail(id, "", CONFIG, GROUP).getRevision());

        input.setContent("##\n##\ntest");
        IllegalArgumentException root = assertThrows(IllegalArgumentException.class, () -> service.publish(id, input));
        assertTrue(root.getMessage().contains("第 3 行，第 1 列"));

        input.setContent("server:\n  port: 8080\n##\n##\ntest\n");
        IllegalArgumentException syntax = assertThrows(IllegalArgumentException.class, () -> service.publish(id, input));
        assertTrue(syntax.getMessage().contains("第 5 行，第 1 列"));
        assertEquals(valid, remoteContent.get());
        assertEquals(1, publishes.get());
    }

    private NacosConfigService service() {
        return new NacosConfigService(new NacosSourceStore(mapper, data.resolve("sources.enc").toString()), mapper);
    }

    private SourceInput connection() {
        SourceInput input = new SourceInput();
        input.setName("一号源");
        input.setAddress("127.0.0.1:" + server.getAddress().getPort());
        input.setUsername("tester");
        input.setPassword(PASSWORD);
        return input;
    }

    private void configRequest(HttpExchange exchange) throws IOException {
        if (!hasToken(exchange)) {
            respond(exchange, 403, "denied");
            return;
        }
        String content = remoteContent.get();
        Map<String, String> query = decode(exchange.getRequestURI().getRawQuery());
        if ("POST".equals(exchange.getRequestMethod())) {
            Map<String, String> form = requestForm(exchange);
            if (content != null && !"example".equals(form.get("appName"))) {
                respond(exchange, 400, "lost appName");
                return;
            }
            publishes.incrementAndGet();
            remoteContent.set(form.get("content"));
            respond(exchange, 200, "true");
            return;
        }
        ObjectNode record = mapper.createObjectNode().put("dataId", CONFIG).put("group", GROUP)
                .put("type", "yaml").put("appName", "example").put("content", content);
        if ("blur".equals(query.get("search"))) {
            searchQuery.set(query);
            ObjectNode list = mapper.createObjectNode().put("totalCount", content == null ? 0 : 1);
            list.putArray("pageItems");
            if (content != null) {
                list.withArray("pageItems").add(record);
            }
            respond(exchange, 200, list.toString());
        } else {
            respond(exchange, 200, content == null ? "" : record.toString());
        }
    }

    private static boolean hasToken(HttpExchange exchange) throws IOException {
        return "test-token".equals(decode(exchange.getRequestURI().getRawQuery()).get("accessToken"));
    }

    private static Map<String, String> requestForm(HttpExchange exchange) throws IOException {
        return decode(StreamUtils.copyToString(exchange.getRequestBody(), StandardCharsets.UTF_8));
    }

    private static Map<String, String> decode(String encoded) throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        if (encoded != null) {
            for (String field : encoded.split("&")) {
                String[] pair = field.split("=", 2);
                if (pair.length == 2) {
                    values.put(URLDecoder.decode(pair[0], "UTF-8"), URLDecoder.decode(pair[1], "UTF-8"));
                }
            }
        }
        return values;
    }

    private static void respond(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = message.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        try (java.io.OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }
}
