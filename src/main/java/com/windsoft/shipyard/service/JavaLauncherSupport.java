package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * @author xiesong
 * @date 2026-12-03
 * @description Java 启动脚本使用的 JSON 参数解析与本机健康检查命令
 */
public final class JavaLauncherSupport {
    private static final ObjectMapper JSON = new ObjectMapper();

    private JavaLauncherSupport() { }

    /**
     * 从标准输入解析参数数组，或检查指定的本机 HTTP 健康地址。
     * @param args 命令类型及可选健康地址
     */
    public static void main(String[] args) {
        try {
            if (args.length == 1 && "arguments".equals(args[0])) {
                JsonNode values = JSON.readTree(System.in);
                if (values == null || !values.isArray()) throw new IllegalArgumentException("Arguments must be a JSON array");
                for (JsonNode value : values) {
                    if (!value.isTextual() || value.textValue().indexOf('\0') >= 0 || value.textValue().contains("\n") || value.textValue().contains("\r")) throw new IllegalArgumentException("Invalid argument");
                }
                for (JsonNode value : values) System.out.write((value.textValue() + "\n").getBytes(StandardCharsets.UTF_8));
                System.out.flush();
            } else if (args.length == 2 && "health".equals(args[0])) {
                if (!healthy(args[1])) System.exit(1);
            } else throw new IllegalArgumentException("Unknown launcher support operation");
        } catch (Exception failure) {
            System.err.println("Java launcher support operation failed");
            System.exit(1);
        }
    }

    private static boolean healthy(String address) throws Exception {
        URI uri = URI.create(address);
        if (!Arrays.asList("http", "https").contains(uri.getScheme()) || !Arrays.asList("localhost", "127.0.0.1", "[::1]", "::1").contains(uri.getHost()) || uri.getUserInfo() != null || uri.getFragment() != null) return false;
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(1500);
        connection.setReadTimeout(1500);
        connection.setInstanceFollowRedirects(false);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) return false;
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream body = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[1024]; int count;
                while ((count = input.read(buffer)) != -1) {
                    body.write(buffer, 0, count);
                    if (body.size() > 8192) return false;
                }
                String text = new String(body.toByteArray(), StandardCharsets.UTF_8).trim();
                if (text.startsWith("{")) {
                    JsonNode object = JSON.readTree(text);
                    String health = object.path("status").asText("");
                    return health.isEmpty() || "UP".equalsIgnoreCase(health);
                }
                return true;
            }
        } finally { connection.disconnect(); }
    }
}
