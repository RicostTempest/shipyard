package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.DatabaseModels.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 数据库连接凭据加密、重启加载、输入限制及密码保留测试
 */
class DatabaseConnectionServiceTest {
    @TempDir Path temp;
    private final ConsoleRelationalStore store=ConsoleStoreFixture.create();
    private DatabaseConnectionService service() { return new DatabaseConnectionService(store); }
    private ConnectionInput input() { ConnectionInput value = new ConnectionInput(); value.setName("test"); value.setDatabase("app"); value.setUsername("operator"); value.setPassword("sensitive-password"); return value; }
    @Test void encryptedCredentialsSurviveReloadAndNeverAppearInList() throws Exception {
        DatabaseConnectionService service = service(); ConnectionView saved = service.save(null, input());
        String text = new ObjectMapper().writeValueAsString(store.loadConnections());
        assertFalse(text.contains("sensitive-password")); assertTrue(text.contains("encryptedPassword"));
        String view = new ObjectMapper().writeValueAsString(service.list()); assertFalse(view.contains("sensitive-password")); assertFalse(view.contains("encryptedPassword"));
        assertTrue(service().list().get(0).isPasswordSet()); assertEquals(saved.getId(), service().list().get(0).getId());
    }
    @Test void blankPasswordPreservesWhileExplicitClearRemoves() {
        DatabaseConnectionService service = service(); ConnectionView saved = service.save(null, input());
        ConnectionInput edited = input(); edited.setPassword(""); assertTrue(service.save(saved.getId(), edited).isPasswordSet());
        edited.setClearPassword(true); assertFalse(service.save(saved.getId(), edited).isPasswordSet()); service.delete(saved.getId()); assertTrue(service.list().isEmpty());
    }
    @Test void missingKeyFailsClosedOnEveryReadRatherThanCreatingEmptyStore() throws Exception {
        service().save(null, input()); org.mockito.Mockito.when(store.loadKey()).thenReturn(null); DatabaseConnectionService service = service();
        assertThrows(IllegalStateException.class, service::list); assertThrows(IllegalStateException.class, service::list);
    }
    @Test void rejectsJdbcUrlInjectionAndUnknownVendors() {
        DatabaseConnectionService service = service(); ConnectionInput value = input(); value.setHost("127.0.0.1/?autoDeserialize=true"); assertThrows(IllegalArgumentException.class, () -> service.save(null, value));
        value.setHost("localhost"); value.setDatabase("app?allowLoadLocalInfile=true"); assertThrows(IllegalArgumentException.class, () -> service.save(null, value)); value.setDatabase("app"); value.setType("SQLITE"); assertThrows(IllegalArgumentException.class, () -> service.save(null, value));
    }
    @Test void savedPasswordIsRedactedFromDriverErrors() {
        DatabaseConnectionService service = service(); ConnectionView saved = service.save(null, input()); String error = service.safeError(service.definition(saved.getId()), new java.sql.SQLException("password=sensitive-password jdbc:mysql://localhost/test failed"));
        assertFalse(error.contains("sensitive-password")); assertFalse(error.contains("jdbc:"));
    }
}
