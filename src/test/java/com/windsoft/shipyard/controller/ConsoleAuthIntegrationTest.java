package com.windsoft.shipyard.controller;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.*;
import java.nio.file.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 默认开启认证、改密、全模块会话、账号撤销及防伪校验集成测试
 */
@SpringBootTest(properties={"app.center.role=FULL_CAPABILITY","app.database.require-existing=false","spring.datasource.url=jdbc:sqlite:target/test-data/console-auth-tests.db","app.upload-dir=target/test-data/auth-uploads","app.auth.enabled=true"})
@AutoConfigureMockMvc
class ConsoleAuthIntegrationTest {
    @TempDir static Path temp;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired com.windsoft.shipyard.service.CenterCapabilities center;
    @Autowired com.windsoft.shipyard.service.ConsoleRelationalStore store;
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",()->"jdbc:sqlite:"+temp.resolve("console.db"));
        registry.add("app.auth.store",()->temp.resolve("users.json").toString());
        registry.add("app.project-console.store",()->temp.resolve("projects.json").toString());
        registry.add("app.runtime-management.store",()->temp.resolve("runtime.json").toString());
    }
    @Test
    void accountLifecycleProtectsAllManagementAndNeverExposesHashes() throws Exception {
        mvc.perform(get("/api/v2/system/overview")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v2/platform-update/status")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/configs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v2/file-manager/roots").header("X-File-Manager-Token","old-token")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v2/auth/login").header("Origin","https://evil.example").contentType("application/json").content("{\"username\":\"admin\",\"password\":\"admin\"}")).andExpect(status().isForbidden());
        MvcResult login=login("admin","admin");MockHttpSession first=(MockHttpSession)login.getRequest().getSession();String csrf=csrf(login);
        mvc.perform(get("/api/v2/users").session(first)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v2/auth/password").session(first).contentType("application/json").content("{\"currentPassword\":\"admin\",\"password\":\"ChangedPassword2026!\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/v2/auth/password").session(first).header("X-CSRF-Token",csrf).contentType("application/json").content("{\"currentPassword\":\"admin\",\"password\":\"ChangedPassword2026!\"}")).andExpect(status().isOk());
        MvcResult fresh=login("admin","ChangedPassword2026!");MockHttpSession session=(MockHttpSession)fresh.getRequest().getSession();csrf=csrf(fresh);
        mvc.perform(get("/api/v2/auth/session"))
                .andExpect(jsonPath("$.data.workbenchTokenSupported").value(true))
                .andExpect(jsonPath("$.data.centerRole").value("FULL_CAPABILITY"))
                .andExpect(jsonPath("$.data.fullCapabilities").value(true));
        mvc.perform(post("/api/v2/auth/workbench/login").contentType("application/json")
                .content("{\"username\":\"admin\",\"password\":\"ChangedPassword2026!\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        String workbench = workbenchBearer("admin", "ChangedPassword2026!");
        mvc.perform(get("/api/v2/auth/session").header("Authorization", workbench))
                .andExpect(jsonPath("$.data.authenticated").value(true))
                .andExpect(jsonPath("$.data.csrfToken").doesNotExist());
        mvc.perform(get("/api/v2/platform-update/status").header("Authorization", workbench)).andExpect(status().isOk());
        mvc.perform(post("/api/v2/auth/logout").session(session).header("Authorization", "Bearer syw1_invalid"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v2/auth/logout").header("Authorization", workbench))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        mvc.perform(get("/api/v2/platform-update/status").header("Authorization", workbench)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v2/file-manager/roots").session(session)).andExpect(status().isOk());
        mvc.perform(get("/api/v2/system/disks").session(session)).andExpect(status().isOk());
        mvc.perform(get("/api/v2/users").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.data[0].passwordHash").doesNotExist()).andExpect(jsonPath("$.data[0].salt").doesNotExist());
        mvc.perform(post("/api/v2/users").session(session).header("X-CSRF-Token",csrf).contentType("application/json").content("{\"username\":\"viewer\",\"password\":\"ViewerPassword2026!\"}")).andExpect(status().isOk());
        MvcResult viewer=login("viewer","ViewerPassword2026!");MockHttpSession viewerSession=(MockHttpSession)viewer.getRequest().getSession();
        mvc.perform(post("/api/v2/auth/password").session(viewerSession).header("X-CSRF-Token",csrf(viewer)).contentType("application/json")
                .content("{\"currentPassword\":\"ViewerPassword2026!\",\"password\":\"ViewerChanged2026!\"}"))
                .andExpect(status().isOk());
        viewer=login("viewer","ViewerChanged2026!");viewerSession=(MockHttpSession)viewer.getRequest().getSession();
        String viewerWorkbench = workbenchBearer("viewer", "ViewerChanged2026!");
        mvc.perform(get("/api/v2/configs").header("Authorization", viewerWorkbench)).andExpect(status().isOk());
        mvc.perform(get("/api/v2/platform-update/status").header("Authorization", viewerWorkbench)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v2/configs").session(viewerSession)).andExpect(status().isOk());
        mvc.perform(put("/api/v2/users/admin").session(viewerSession).header("X-CSRF-Token",csrf(viewer)).contentType("application/json")
                .content("{\"enabled\":true,\"password\":\"TakeOverPassword2026!\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/v2/users/admin").session(viewerSession).header("X-CSRF-Token",csrf(viewer)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/platform-update/settings").session(viewerSession)).andExpect(status().isForbidden());
        // 更新配置、记录和上传都由服务端按真实会话限制，不能伪造账号请求头。
        for(String endpoint:new String[]{"settings","defaults","status","activity","logs","startup-log"}) {
            mvc.perform(get("/api/v2/platform-update/"+endpoint).session(viewerSession).header("X-Username","admin"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        }
        mvc.perform(put("/api/v2/platform-update/settings").session(viewerSession).header("X-CSRF-Token",csrf(viewer)).contentType("application/json").content("{}"))
            .andExpect(status().isForbidden());
        mvc.perform(multipart("/api/v2/platform-update/upload").file(new org.springframework.mock.web.MockMultipartFile("file","test.jar","application/java-archive",new byte[]{1})).session(viewerSession).header("X-CSRF-Token",csrf(viewer)))
            .andExpect(status().isForbidden());
        mvc.perform(get("/api/v2/platform-update/status").session(session)).andExpect(status().isOk());
        mvc.perform(get("/api/capabilities").session(session)).andExpect(jsonPath("$.platformUpdateAdminOnly").value(true));
        mvc.perform(multipart("/api/v2/platform-update/upload").file(new org.springframework.mock.web.MockMultipartFile("file","invalid.jar","application/java-archive",new byte[]{1}))
                .session(session).header("X-CSRF-Token",csrf)).andExpect(status().isBadRequest());
        mvc.perform(put("/api/v2/platform-update/settings").session(session).contentType("application/json").content("{}"))
            .andExpect(status().isForbidden());
        mvc.perform(delete("/api/v2/users/admin").session(session).header("X-CSRF-Token",csrf)).andExpect(status().isBadRequest());
        mvc.perform(put("/api/v2/users/viewer").session(session).header("X-CSRF-Token",csrf).contentType("application/json").content("{\"enabled\":false}")).andExpect(status().isOk());
        mvc.perform(get("/api/v2/configs").header("Authorization", viewerWorkbench)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v2/auth/session").session(viewerSession)).andExpect(jsonPath("$.data.authenticated").value(false));
        String saved=mapper.writeValueAsString(store.loadAccounts());
        assertFalse(saved.contains("ChangedPassword2026!"));assertFalse(saved.contains("\"password\""));
        mvc.perform(post("/api/v2/auth/logout").session(session).header("X-CSRF-Token",csrf)).andExpect(status().isOk());
    }
    @Test
    void platformUpdateFailsClosedWhenAuthenticationDisabled() throws Exception {
        com.windsoft.shipyard.service.ConsoleAuthService disabled=org.mockito.Mockito.mock(com.windsoft.shipyard.service.ConsoleAuthService.class);
        org.mockito.Mockito.when(disabled.isEnabled()).thenReturn(false);
        com.windsoft.shipyard.config.ConsoleAuthFilter filter=new com.windsoft.shipyard.config.ConsoleAuthFilter(disabled,mapper,center);
        for(String path:new String[]{"/api/v2/platform-update/settings","/api/v2/platform-update/upload","/api/platform-update/settings","/api/v2/platform-update;anything/status"}) {
            org.springframework.mock.web.MockHttpServletRequest request=new org.springframework.mock.web.MockHttpServletRequest("GET",path);
            request.setServletPath(path);
            org.springframework.mock.web.MockHttpServletResponse response=new org.springframework.mock.web.MockHttpServletResponse();
            javax.servlet.FilterChain chain=org.mockito.Mockito.mock(javax.servlet.FilterChain.class);
            filter.doFilter(request,response,chain);
            assertEquals(403,response.getStatus());assertEquals(403,mapper.readTree(response.getContentAsString()).get("code").asInt());
            org.mockito.Mockito.verifyNoInteractions(chain);
        }
    }
    private MvcResult login(String username,String password) throws Exception {
        return mvc.perform(post("/api/v2/auth/login").contentType("application/json").content(mapper.writeValueAsString(java.util.Collections.singletonMap("username",username)).replace("}",",\"password\":\""+password+"\"}"))).andExpect(status().isOk()).andReturn();
    }
    private String workbenchBearer(String username, String password) throws Exception {
        String input = mapper.createObjectNode().put("username", username).put("password", password)
                .put("installationId", UUID.randomUUID().toString()).toString();
        MvcResult result = mvc.perform(post("/api/v2/auth/workbench/login").contentType("application/json").content(input))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andExpect(jsonPath("$.data.expiresAt").isNumber()).andReturn();
        return "Bearer " + mapper.readTree(result.getResponse().getContentAsString()).at("/data/token").asText();
    }
    private String csrf(MvcResult result) throws Exception { return mapper.readTree(result.getResponse().getContentAsString()).path("data").path("csrfToken").asText(); }
}
