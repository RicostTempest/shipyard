package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.DatabaseModels.*;
import com.windsoft.shipyard.service.DatabaseConnectionService.Definition;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 验证 PostgreSQL 数据库枚举、连接隔离和目标库 Schema 读取
 */
class DatabaseCatalogServiceTest {
    private DatabaseConnectionService service() { return new DatabaseConnectionService(ConsoleStoreFixture.create()); }
    private Definition definition(String database) {
        Definition d = new Definition(); d.setId("pg"); d.setName("PG"); d.setType("POSTGRESQL"); d.setDatabase(database);
        d.setHost("catalog-unit.invalid"); d.setPort(5432); d.setUsername("operator"); d.setSslMode("DISABLED"); return d;
    }
    private Connection schemas(String database, String schema) throws SQLException {
        Connection c = mock(Connection.class); Statement s = mock(Statement.class); ResultSet rows = mock(ResultSet.class);
        when(c.getCatalog()).thenReturn(database); when(c.getSchema()).thenReturn(schema); when(c.createStatement()).thenReturn(s);
        when(s.executeQuery(anyString())).thenReturn(rows); when(rows.next()).thenReturn(true, false); when(rows.getString(1)).thenReturn(schema); return c;
    }
    @Test void targetIsIndependentAndKeepsCredentialsAndTls() {
        DatabaseConnectionService service = service(); Definition original = definition("primary"); original.setEncryptedPassword("ciphertext");
        Definition target = service.targetDatabase(original, "omni_knowledge"); assertNotSame(original, target);
        assertEquals("primary", original.getDatabase()); assertEquals("omni_knowledge", target.getDatabase());
        assertEquals(original.getHost(), target.getHost()); assertEquals(5432, target.getPort()); assertEquals("operator", target.getUsername());
        assertEquals("ciphertext", target.getEncryptedPassword()); assertEquals("DISABLED", target.getSslMode());
        assertSame(original, service.targetDatabase(original, null));
    }
    @Test void rejectsOtherVendorsAndControlCharacters() {
        DatabaseConnectionService service = service(); Definition d = definition("primary");
        d.setType("MYSQL"); assertThrows(IllegalArgumentException.class, () -> service.targetDatabase(d, "other"));
        d.setType("ORACLE"); assertThrows(IllegalArgumentException.class, () -> service.targetDatabase(d, "other"));
        d.setType("POSTGRESQL"); assertThrows(IllegalArgumentException.class, () -> service.targetDatabase(d, "db\nother"));
    }
    @Test void listsConnectableNonTemplateDatabasesAndClosesResources() throws Exception {
        DatabaseConnectionService service = spy(service()); Definition d = definition("primary"); Connection c = mock(Connection.class);
        Statement s = mock(Statement.class); ResultSet rows = mock(ResultSet.class);
        doReturn(d).when(service).definition("pg"); doReturn(c).when(service).open(d); when(c.getCatalog()).thenReturn("primary");
        when(c.createStatement()).thenReturn(s); when(s.executeQuery(anyString())).thenReturn(rows);
        when(rows.next()).thenReturn(true, true, false); when(rows.getString(1)).thenReturn("omni_knowledge", "primary");
        DatabaseView view = service.databases("pg"); assertEquals(Arrays.asList("omni_knowledge", "primary"), view.getDatabases());
        assertEquals("primary", view.getDefaultDatabase()); verify(s).executeQuery(contains("datallowconn AND NOT datistemplate AND has_database_privilege(oid, 'CONNECT')"));
        verify(s).setQueryTimeout(10); verify(s).setMaxRows(2049); verify(rows).close(); verify(s).close(); verify(c).close();
    }
    @Test void readsSchemasFromSelectedDatabaseInsteadOfDefault() throws Exception {
        DatabaseConnectionService service = spy(service()); Definition original = definition("primary");
        Connection first = schemas("primary", "public"), second = schemas("omni_knowledge", "knowledge");
        doReturn(original).when(service).definition("pg");
        doAnswer(call -> "omni_knowledge".equals(((Definition)call.getArgument(0)).getDatabase()) ? second : first).when(service).open(any());
        SchemaView a = service.schemas("pg", "primary"), b = service.schemas("pg", "omni_knowledge");
        assertEquals("public", a.getDefaultSchema()); assertEquals("primary", a.getDatabase());
        assertEquals(Collections.singletonList("knowledge"), b.getSchemas()); assertEquals("omni_knowledge", b.getDatabase());
        assertEquals("primary", original.getDatabase()); verify(first).close(); verify(second).close();
    }
    @Test void inaccessibleTargetFailsWithoutFallbackToDefault() throws Exception {
        DatabaseConnectionService service = spy(service()); Definition original = definition("primary"); doReturn(original).when(service).definition("pg");
        doThrow(new SQLException("permission denied")).when(service).open(any());
        assertThrows(IllegalArgumentException.class, () -> service.schemas("pg", "other"));
        verify(service).open(argThat(d -> "other".equals(d.getDatabase()))); verify(service, never()).open(original);
    }
    @Test void databasePathCannotInjectJdbcOptions() throws Exception {
        java.lang.reflect.Method method = DatabaseConnectionService.class.getDeclaredMethod("encodeDatabase", String.class); method.setAccessible(true);
        assertEquals("db%3Fsslmode%3Ddisable%2Fwith%20space", method.invoke(service(), "db?sslmode=disable/with space"));
    }
}
