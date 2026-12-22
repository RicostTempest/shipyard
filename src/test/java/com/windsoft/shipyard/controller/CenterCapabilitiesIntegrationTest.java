package com.windsoft.shipyard.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 发布执行中心的持久化维护状态、打包限制及参数值更新集成测试
 */
@SpringBootTest(properties = {"app.center.unlock-key=test-center-key",
        "app.auth.enabled=true", "app.auth.default-username=admin", "app.auth.default-password=admin",
        "app.database.require-existing=false"})
@AutoConfigureMockMvc
class CenterCapabilitiesIntegrationTest {
    @TempDir static Path temp;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + temp.resolve("center.db"));
        registry.add("app.upload-dir", () -> temp.resolve("uploads").toString());
        registry.add("app.resource-root", () -> temp.resolve("resources").toString());
        registry.add("app.auth.store", () -> temp.resolve("users.json").toString());
        registry.add("app.project-console.store", () -> temp.resolve("projects.json").toString());
        registry.add("app.runtime-management.store", () -> temp.resolve("runtime.json").toString());
    }

    @Test
    void allowsPublishingOperationsAndRestrictsPackagingSqlUploadAndSettings() throws Exception {
        String password = "ChangedCenterPassword!";
        MvcResult initial = login("admin");
        mvc.perform(asSession(post("/api/v2/auth/password"), initial).content(
                "{\"currentPassword\":\"admin\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk());
        MvcResult unlocked = login(password);
        MvcResult locked = login(password);
        mvc.perform(post("/api/v2/auth/center-unlock").session(session(unlocked))
                .contentType("application/json").content("{\"key\":\"test-center-key\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(asSession(post("/api/v2/auth/center-unlock"), unlocked).content("{\"key\":\"admin\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("维护密钥错误"));
        mvc.perform(get("/api/v2/auth/session").session(session(locked)))
                .andExpect(jsonPath("$.data.fullCapabilities").value(false));
        mvc.perform(get("/legacy").session(session(locked))).andExpect(status().isOk()).andExpect(view().name("index"))
                .andExpect(model().attribute("canEditProjectSettings", false));

        String config = "{\"code\":\"test-center\",\"name\":\"Test Service\",\"filePattern\":\".*\\\\.jar$\","
                + "\"command\":\"echo ready\",\"deployPath\":\"target/test-data/releases\",\"deployType\":\"BACKEND\"}";
        MvcResult created = mvc.perform(asSession(post("/api/v2/configs"), locked).content(config))
                .andExpect(status().isCreated()).andReturn();
        long id = data(created).path("id").asLong();
        String base = "/api/v2/configs/" + id;
        for (String route : new String[]{base + "/releases", base + "/releases/1/dependency-exports",
                base + "/runtime/docker-run", "/api/v2/docker-images/imports", "/api/v2/docker-images/remove",
                "/api/v2/docker-images/artifacts", "/api/v2/docker-images/artifacts/restore"}) {
            mvc.perform(asSession(post(route), locked).content("{}"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        }
        mvc.perform(asSession(post("/api/v2/dbx-installation/service/image-imports"), locked)
                .param("filename", "dbx.tar").contentType("application/octet-stream").content("invalid archive"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").isNotEmpty());
        mvc.perform(asSession(post("/api/v2/environment-bundles/exports"), locked).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(base + "/releases").session(session(locked))).andExpect(status().isOk());
        mvc.perform(get(base + "/runtime").session(session(locked))).andExpect(status().isOk());
        mvc.perform(asSession(put(base), locked).content(config)).andExpect(status().isForbidden());
        mvc.perform(asSession(put("/api/configs/" + id), locked).content(config)).andExpect(status().isForbidden());
        mvc.perform(asSession(put(base + "/runtime/health"), locked).content("{}"))
                .andExpect(status().isForbidden());
        MockMultipartFile sql = new MockMultipartFile("file", "001-init.sql", "application/sql",
                "SELECT 1;".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        mvc.perform(multipart(base + "/sql-scripts").file(sql).session(session(locked))
                .header("X-CSRF-Token", data(locked).path("csrfToken").asText()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        mvc.perform(asSession(post("/api/v2/auth/center-unlock"), unlocked).content("{\"key\":\"test-center-key\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fullCapabilities").value(true))
                .andExpect(jsonPath("$.data.key").doesNotExist());
        mvc.perform(get("/api/v2/auth/session").session(session(locked)))
                .andExpect(jsonPath("$.data.fullCapabilities").value(true));
        mvc.perform(asSession(post(base + "/releases"), locked).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(multipart(base + "/sql-scripts").file(sql).session(session(unlocked))
                .header("X-CSRF-Token", data(unlocked).path("csrfToken").asText()))
                .andExpect(status().isOk());
        MvcResult uploaded = mvc.perform(get(base + "/sql-scripts").session(session(locked)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].script.fileName").value("001-init.sql")).andReturn();
        String script = base + "/sql-scripts/" + data(uploaded).get(0).path("script").path("id").asText();
        mvc.perform(asSession(delete(script), unlocked)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        mvc.perform(get(base + "/sql-scripts").session(session(locked)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        MvcResult secondUpload = mvc.perform(multipart(base + "/sql-scripts").file(sql).session(session(unlocked))
                .header("X-CSRF-Token", data(unlocked).path("csrfToken").asText()))
                .andExpect(status().isOk()).andReturn();
        String secondScript = base + "/sql-scripts/" + data(secondUpload).path("id").asText();
        mvc.perform(multipart("/api/v2/projects/import/previews").file(new MockMultipartFile("file", "invalid.zip",
                "application/zip", new byte[]{1})).session(session(locked)).header("X-CSRF-Token", data(locked).path("csrfToken").asText()))
                .andExpect(status().isBadRequest());

        String parameters = base + "/parameters";
        mvc.perform(asSession(put(parameters), unlocked).content("{\"runtime\":\"JAVA\",\"parameters\":["
                + "{\"name\":\"PORT\",\"label\":\"Port\",\"value\":\"8080\",\"defaultValue\":\"8000\",\"required\":true},"
                + "{\"name\":\"DB_PASSWORD\",\"secret\":true,\"required\":true,\"value\":\"saved-secret\"}]}"))
                .andExpect(status().isOk());
        MockMultipartFile env = new MockMultipartFile("file", ".env", "text/plain",
                "PORT=8030\nDB_PASSWORD=imported-secret\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        mvc.perform(multipart(base + "/parameters/import-env").file(env).session(session(unlocked))
                .header("X-CSRF-Token", data(unlocked).path("csrfToken").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.parameters[0].value").value("8030"))
                .andExpect(jsonPath("$.data.parameters[1].value").doesNotExist());
        mvc.perform(asSession(post("/api/v2/auth/center-lock"), locked).content("{\"key\":\"wrong\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v2/auth/session").session(session(locked)))
                .andExpect(jsonPath("$.data.fullCapabilities").value(true));
        mvc.perform(asSession(post("/api/v2/auth/center-lock"), locked).content("{\"key\":\"test-center-key\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fullCapabilities").value(false));
        mvc.perform(asSession(post(base + "/releases"), unlocked).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(asSession(delete(secondScript), unlocked)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        mvc.perform(get(secondScript + "/download").session(session(unlocked)))
                .andExpect(status().isOk()).andExpect(content().bytes(sql.getBytes()));
        mvc.perform(asSession(put(parameters), locked).content("{\"runtime\":\"BAD\",\"script\":\"bad.sh\",\"parameters\":["
                + "{\"name\":\"PORT\",\"label\":\"Bad label\",\"value\":\"8081\",\"defaultValue\":\"9000\",\"secret\":true},"
                + "{\"name\":\"DB_PASSWORD\",\"value\":null}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.runtime").value("JAVA"))
                .andExpect(jsonPath("$.data.script").isEmpty())
                .andExpect(jsonPath("$.data.parameters[0].label").value("Port"))
                .andExpect(jsonPath("$.data.parameters[0].defaultValue").value("8000"))
                .andExpect(jsonPath("$.data.parameters[0].value").value("8081"))
                .andExpect(jsonPath("$.data.parameters[0].required").value(true))
                .andExpect(jsonPath("$.data.parameters[0].secret").value(false))
                .andExpect(jsonPath("$.data.parameters[1].value").doesNotExist());
        mvc.perform(asSession(put(parameters), locked).content("{\"parameters\":[{\"name\":\"NEW\",\"value\":\"value\"}]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(multipart(base + "/parameters/import-env").file(env).session(session(locked))
                .header("X-CSRF-Token", data(locked).path("csrfToken").asText()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        mvc.perform(asSession(post("/api/v2/auth/logout"), unlocked)).andExpect(status().isOk());
        login(password);
    }

    private MvcResult login(String password) throws Exception {
        return mvc.perform(post("/api/v2/auth/login").contentType("application/json")
                .content("{\"username\":\"admin\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.centerRole").value("RELEASE_EXECUTION"))
                .andExpect(jsonPath("$.data.fullCapabilities").value(false)).andReturn();
    }

    private MockHttpServletRequestBuilder asSession(MockHttpServletRequestBuilder request, MvcResult login) throws Exception {
        return request.session(session(login)).header("X-CSRF-Token", data(login).path("csrfToken").asText())
                .contentType("application/json");
    }

    private MockHttpSession session(MvcResult login) {
        return (MockHttpSession) login.getRequest().getSession(false);
    }

    private JsonNode data(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString()).path("data");
    }
}
