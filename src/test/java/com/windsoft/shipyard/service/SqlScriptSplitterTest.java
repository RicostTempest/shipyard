package com.windsoft.shipyard.service;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description MySQL、PostgreSQL 和 Oracle 脚本边界及拒绝策略测试
 */
class SqlScriptSplitterTest {
    @Test void splitsSimpleSqlButNotQuotedSemicolonsOrComments() {
        List<String> values = SqlScriptSplitter.split("-- head;\nselect 'a;b'; /* ; */ select \"x;y\";", "POSTGRESQL");
        assertEquals(2, values.size()); assertTrue(values.get(0).contains("a;b"));
    }
    @Test void mysqlDelimiterKeepsProcedureTogether() {
        List<String> values = SqlScriptSplitter.split("DELIMITER $$\nCREATE PROCEDURE p() BEGIN SELECT 'a;'; SELECT 2; END$$\nDELIMITER ;\nSELECT 3;", "MYSQL");
        assertEquals(2, values.size()); assertTrue(values.get(0).contains("SELECT 2;")); assertEquals("SELECT 3", values.get(1));
    }
    @Test void postgresDollarQuotedBodyAndNestedComments() {
        List<String> values = SqlScriptSplitter.split("DO $body$ BEGIN RAISE NOTICE 'ok;'; END; $body$; /* outer /* inner */ x */ SELECT 2;", "POSTGRESQL");
        assertEquals(2, values.size());
    }
    @Test void oracleAnonymousBlockAndQQuotes() {
        List<String> values = SqlScriptSplitter.split("DECLARE x varchar2(30); BEGIN x := q'[a;b]'; NULL; END;\n/\nSELECT 1 FROM dual;", "ORACLE");
        assertEquals(2, values.size()); assertTrue(values.get(0).endsWith("END;")); assertEquals("SELECT 1 FROM dual", values.get(1));
    }
    @Test void oracleCreateOrReplaceKeepsBody() {
        assertEquals(2, SqlScriptSplitter.split("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END;\n/\nSELECT 2 FROM dual;", "ORACLE").size());
    }
    @Test void rejectsUnclosedTokensBeforeAnyExecution() {
        for (String sql : Arrays.asList("select 'oops", "select 1; /* missing", "DO $x$ BEGIN END;")) assertThrows(IllegalArgumentException.class, () -> SqlScriptSplitter.split(sql, "POSTGRESQL"));
    }
    @Test void rejectsClientCommandsAndMysqlExecutableComments() {
        for (String sql : Arrays.asList("\\i other.sql", "COPY t FROM STDIN;", "SOURCE other.sql", "/*!40101 SET NAMES utf8 */;")) assertThrows(IllegalArgumentException.class, () -> SqlScriptSplitter.split(sql, sql.startsWith("/*") || sql.startsWith("SOURCE") ? "MYSQL" : "POSTGRESQL"));
    }
    @Test void rejectsEmptyScript() {
        assertThrows(IllegalArgumentException.class, () -> SqlScriptSplitter.split("-- only comment", "MYSQL"));
    }
    @Test void splitsMoreThanFiveHundredStatementsInOrder() {
        String sql = String.join(";\n", Collections.nCopies(500, "SELECT 1")) + ";\nSELECT 501;";
        List<String> statements = SqlScriptSplitter.split(sql, "MYSQL");
        assertEquals(501, statements.size());
        assertEquals("SELECT 501", statements.get(500));
    }
    @Test void mysqlMinusIsNotAlwaysACommentAndPostgresEscapeStringKeepsSemicolon() {
        assertEquals(2, SqlScriptSplitter.split("SELECT 1--2; SELECT 3;", "MYSQL").size());
        assertEquals(2, SqlScriptSplitter.split("SELECT E'escaped\\\';body'; SELECT 2;", "POSTGRESQL").size());
    }

}
