package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.DatabaseModels.*;
import com.windsoft.shipyard.service.DatabaseConnectionService.Definition;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 使用隔离 SQLite JDBC 验证查询结果、脚本快照与事务回滚，不冒充目标数据库兼容实测
 */
class DatabaseExecutionServiceTest {
    @TempDir Path temp;
    private DatabaseExecutionService executor;
    private DatabaseConnectionService connections;
    @BeforeEach void setup() throws Exception {
        connections = mock(DatabaseConnectionService.class); Definition d = new Definition(); d.setId("test"); d.setName("isolated"); d.setType("MYSQL");
        when(connections.definition("test")).thenReturn(d); when(connections.open(d)).thenAnswer(call -> DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("execution.db")));
        when(connections.safeError(eq(d), any(SQLException.class))).thenAnswer(call -> ((SQLException) call.getArgument(1)).getMessage());
        executor = new DatabaseExecutionService(connections, mock(FileManagerService.class));
    }
    @AfterEach void close() { executor.shutdown(); }
    private ExecuteInput sql(String text) { ExecuteInput v = new ExecuteInput(); v.setConnectionId("test"); v.setSql(text); v.setConfirmed(true); return v; }
    private ExecutionView waitFor(ExecutionView job) throws Exception { for (int i = 0; i < 200; i++) { ExecutionView value = executor.get(job.getId()); if (value.getFinishedAt() != 0) return value; Thread.sleep(10); } throw new AssertionError("SQL task timeout"); }
    @Test void readsResultsDuplicateLabelsAndNullsWithoutLosingColumnOrder() throws Exception {
        ExecutionView value = waitFor(executor.submit(sql("SELECT 1 AS a, NULL AS a, '中文' AS text;")));
        assertEquals("SUCCESS", value.getState()); assertEquals(Arrays.asList("a", "a", "text"), value.getResults().get(0).getColumns()); assertEquals(Arrays.asList("1", null, "中文"), value.getResults().get(0).getRows().get(0));
    }
    @Test void queryResultRowLimitIsExplicitlyMarked() throws Exception {
        ExecuteInput input = sql("SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3;"); input.setMaxRows(2); StatementResult result = waitFor(executor.submit(input)).getResults().get(0);
        assertEquals(2, result.getRows().size()); assertTrue(result.isTruncated());
    }
    @Test void stopsOnFirstErrorAndReportsCompletedStatements() throws Exception {
        ExecutionView value = waitFor(executor.submit(sql("CREATE TABLE demo(id INTEGER); INSERT INTO demo VALUES(1); INVALID SQL; INSERT INTO demo VALUES(2);")));
        assertEquals("FAILED", value.getState()); assertEquals(3, value.getResults().size()); assertNotNull(value.getResults().get(2).getError());
        assertEquals("1", waitFor(executor.submit(sql("SELECT COUNT(*) FROM demo"))).getResults().get(0).getRows().get(0).get(0));
    }
    @Test void commitsMoreThanFiveHundredStatementsInOneBatch() throws Exception {
        ExecutionView setup = waitFor(executor.submit(sql("CREATE TABLE demo(id INTEGER);")));
        assertEquals("SUCCESS", setup.getState());
        String script = String.join(";\n", Collections.nCopies(500, "INSERT INTO demo VALUES(1)"))
                + ";\nINSERT INTO demo VALUES(501);";
        ExecuteInput input = sql(script);
        input.setTransaction(true);

        ExecutionView batch = waitFor(executor.submit(input));
        assertEquals("SUCCESS", batch.getState());
        assertEquals("COMMITTED", batch.getTransactionState());
        assertEquals(501, batch.getTotalStatements());
        assertEquals(501, batch.getCompletedStatements());

        ExecutionView persisted = waitFor(executor.submit(sql("SELECT COUNT(*), MAX(id) FROM demo;")));
        assertEquals("SUCCESS", persisted.getState());
        assertEquals(Arrays.asList("501", "501"), persisted.getResults().get(0).getRows().get(0));
    }
    @Test void transactionRollsBackDmlBatchAndRejectsDdlBeforeRunning() throws Exception {
        waitFor(executor.submit(sql("CREATE TABLE demo(id INTEGER UNIQUE);"))); ExecuteInput input = sql("INSERT INTO demo VALUES(1); INSERT INTO demo VALUES(1);"); input.setTransaction(true);
        ExecutionView failed = waitFor(executor.submit(input)); assertEquals("ROLLED_BACK", failed.getTransactionState()); assertEquals("FAILED", failed.getState());
        assertEquals("0", waitFor(executor.submit(sql("SELECT COUNT(*) FROM demo"))).getResults().get(0).getRows().get(0).get(0));
        input.setSql("DROP TABLE demo"); assertThrows(IllegalArgumentException.class, () -> executor.submit(input));
    }
    @Test void serverFileExecutesExactPreviewAndChangedFileIsRejected() throws Exception {
        Path file = temp.resolve("release.sql"); Files.write(file, "SELECT 42 AS answer;".getBytes(StandardCharsets.UTF_8)); ScriptPreview preview = executor.preview(file.toString());
        ExecuteInput input = sql(null); input.setScriptPath(preview.getPath()); input.setScriptHash(preview.getHash());
        assertEquals("42", waitFor(executor.submit(input)).getResults().get(0).getRows().get(0).get(0));
        Files.write(file, "SELECT 99;".getBytes(StandardCharsets.UTF_8)); assertThrows(IllegalArgumentException.class, () -> executor.submit(input));
    }
    @Test void invalidScriptAndMissingConfirmationNeverOpenDatabase() throws Exception {
        ExecuteInput input = sql("SELECT 1"); input.setConfirmed(false); assertThrows(IllegalArgumentException.class, () -> executor.submit(input));
        input.setConfirmed(true); input.setSql("SELECT 'unterminated"); assertThrows(IllegalArgumentException.class, () -> executor.submit(input)); verify(connections, never()).open(any());
        Path text = temp.resolve("not-sql.txt"); Files.write(text, new byte[0]); assertThrows(IllegalArgumentException.class, () -> executor.preview(text.toString()));
    }
    @Test void postgresEditorAndServerScriptUseCapturedDatabaseAndSchema() throws Exception {
        Definition original = connections.definition("test"); original.setType("POSTGRESQL"); original.setDatabase("primary");
        Definition target = new Definition(); target.setId("test"); target.setName("isolated"); target.setType("POSTGRESQL"); target.setDatabase("omni_knowledge");
        when(connections.targetDatabase(original, "omni_knowledge")).thenReturn(target);
        when(connections.open(target)).thenAnswer(call -> DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("selected.db")));
        ExecuteInput editor = sql("SELECT 42 AS answer"); editor.setDatabase("omni_knowledge"); editor.setSchema("public");
        ExecutionView result = waitFor(executor.submit(editor)); assertEquals("SUCCESS", result.getState());
        assertEquals("omni_knowledge", result.getDatabase()); assertEquals("public", result.getSchema());
        Path file = temp.resolve("selected.sql"); Files.write(file, "SELECT 99".getBytes(StandardCharsets.UTF_8));
        ScriptPreview preview = executor.preview(file.toString()); ExecuteInput script = sql(null);
        script.setDatabase("omni_knowledge"); script.setSchema("knowledge"); script.setScriptPath(file.toString()); script.setScriptHash(preview.getHash());
        ExecutionView second = waitFor(executor.submit(script)); assertEquals("SUCCESS", second.getState()); assertEquals("omni_knowledge", second.getDatabase());
        verify(connections, times(2)).open(target); verify(connections, never()).open(original);
        verify(connections).applySchema(any(), eq(target), eq("public")); verify(connections).applySchema(any(), eq(target), eq("knowledge"));
        assertEquals("primary", original.getDatabase());
    }

    @Test void mysqlResultIdentifiesSelectedCatalogWithoutPgDatabaseOverride() throws Exception {
        ExecuteInput input = sql("SELECT 1"); input.setSchema("analytics");
        ExecutionView result = waitFor(executor.submit(input)); assertEquals("SUCCESS", result.getState()); assertEquals("analytics", result.getDatabase());
        verify(connections, never()).targetDatabase(any(), anyString());
    }

}
