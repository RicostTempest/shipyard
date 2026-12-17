package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.DatabaseModels.SchemaView;
import com.windsoft.shipyard.service.DatabaseConnectionService.Definition;
import java.nio.file.Path;
import java.sql.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 验证三种数据库会话 Schema 切换、名称转义及跨 Schema 注入防护
 */
class DatabaseSchemaServiceTest {
    @TempDir Path temp;
    private DatabaseConnectionService service() { return new DatabaseConnectionService(ConsoleStoreFixture.create()); }
    private Definition definition(String type) { Definition d = new Definition(); d.setId("sample"); d.setType(type); return d; }
    private Connection connection(String name) throws Exception {
        Connection c = mock(Connection.class); Statement s = mock(Statement.class);
        when(c.createStatement()).thenReturn(s);
        when(c.getCatalog()).thenReturn(name); when(c.getSchema()).thenReturn(name);
        when(s.executeQuery(anyString())).thenAnswer(call -> { ResultSet r=mock(ResultSet.class); when(r.next()).thenReturn(true,false);when(r.getString(1)).thenReturn(name);return r; });
        return c;
    }
    @Test void mysqlSelectsCatalogNotSchema() throws Exception {
        Connection c=connection("app");service().applySchema(c,definition("MYSQL"),"app");verify(c).setCatalog("app");verify(c,never()).setSchema(anyString());
    }
    @Test void postgresUsesSafelyQuotedDriverSchemaApi() throws Exception {
        Connection c=connection("mixed Case");service().applySchema(c,definition("POSTGRESQL"),"mixed Case");verify(c).setSchema("mixed Case");
    }
    @Test void oracleQuotesValidatedIdentifierIncludingEmbeddedQuote() throws Exception {
        Connection c=connection("APP\"ONE");service().applySchema(c,definition("ORACLE"),"APP\"ONE");
        verify(c.createStatement()).execute("ALTER SESSION SET CURRENT_SCHEMA = \"APP\"\"ONE\"");
    }
    @Test void schemaOutsideVisibleListCannotReachSessionChange() throws Exception {
        Connection c=connection("app");assertThrows(SQLException.class,()->service().applySchema(c,definition("MYSQL"),"app; DROP DATABASE app"));
        verify(c,never()).setCatalog(anyString());verify(c,never()).setSchema(anyString());
    }
    @Test void emptySchemaPreservesLegacyDefaultWithoutMetadataQuery() throws Exception {
        Connection c=connection("app");service().applySchema(c,definition("MYSQL"),null);verify(c,never()).createStatement();
    }
    @Test void listsDefaultSchemaAndClosesMetadataConnection() throws Exception {
        DatabaseConnectionService service=spy(service());Definition d=definition("MYSQL");Connection c=connection("app");
        doReturn(d).when(service).definition("sample");doReturn(c).when(service).open(d);
        SchemaView result=service.schemas("sample");assertEquals("app",result.getDefaultSchema());assertEquals(1,result.getSchemas().size());verify(c).close();
    }
}
