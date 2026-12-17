package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author xiesong
 * @date 2026-12-02
 * @description 验证代理保留前缀选项与旧代理规则的兼容性
 */
class ServiceProxyServiceTest {
    @TempDir
    Path root;

    @Test
    void rendersPrefixAwareAndLegacyRoutesWithScopedCookies() throws IOException {
        Path config = Files.createDirectories(root.resolve("conf/nginx")).resolve("routes.conf");
        String legacy = "# shipyard-routes [{\"name\":\"旧服务\",\"slug\":\"legacy\",\"port\":18120}]\n";
        Files.write(config, legacy.getBytes(StandardCharsets.UTF_8));
        MockEnvironment environment = new MockEnvironment().withProperty("SHIPYARD_INSTALL_DIR", root.toString());
        ServiceProxyService proxy = new ServiceProxyService(new ObjectMapper(), environment);

        ServiceProxyService.State state = proxy.state();
        assertFalse(state.getRoutes().get(0).isPreservePrefix());
        ServiceProxyService.Route dbx = new ServiceProxyService.Route();
        dbx.setName("DBX 工作台");
        dbx.setSlug("dbx");
        dbx.setPort(4224);
        dbx.setPreservePrefix(true);
        state.getRoutes().add(dbx);
        assertTrue(proxy.save(state.getRoutes()).getRoutes().get(1).isPreservePrefix());

        String rendered = new String(Files.readAllBytes(config), StandardCharsets.UTF_8);
        assertTrue(rendered.contains("proxy_pass http://127.0.0.1:18120/;\n    proxy_cookie_path / /apps/legacy/;"));
        assertTrue(rendered.contains("location ^~ /apps/dbx/ {\n    auth_request /__shipyard_proxy_access;"));
        assertTrue(rendered.contains("proxy_pass http://127.0.0.1:4224;\n    proxy_cookie_path ~^/.* /apps/dbx/;"));
    }
}
