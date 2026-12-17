package com.windsoft.shipyard.service;

import java.util.*;
import java.util.regex.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 感知字符串、注释、美元引号与过程块的 JDBC SQL 脚本分句
 */
public final class SqlScriptSplitter {
    private SqlScriptSplitter() { }
    /** 按方言拆分完整脚本，在执行任何语句前拒绝无法安全解析的客户端命令。
     * @param source SQL 文本
     * @param type MYSQL、POSTGRESQL 或 ORACLE
     * @return 原始顺序的语句
     * @throws IllegalArgumentException 脚本为空、未闭合、过长或包含不支持的客户端指令
     */
    public static List<String> split(String source, String type) {
        if (source == null || source.trim().isEmpty()) throw new IllegalArgumentException("请输入 SQL 或选择服务器 SQL 脚本");
        if (source.length() > 2 * 1024 * 1024) throw new IllegalArgumentException("SQL 最大为 2 MiB");
        boolean mysql = "MYSQL".equals(type), oracle = "ORACLE".equals(type), postgres = "POSTGRESQL".equals(type);
        if (mysql && source.contains("/*!")) throw new IllegalArgumentException("请先将 MySQL 版本条件注释转换为普通 SQL；执行器不静默跳过可执行注释");
        String text = source.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        List<String> statements = new ArrayList<>(); StringBuilder current = new StringBuilder();
        String delimiter = ";", dollar = null; char quote = 0, oracleQuoteEnd = 0; int block = 0; boolean lineComment = false;
        boolean lineStart = true, escapeQuote = false;
        for (int i = 0; i < text.length();) {
            char ch = text.charAt(i); char next = i + 1 < text.length() ? text.charAt(i + 1) : 0;
            if (lineStart && quote == 0 && dollar == null && block == 0 && oracleQuoteEnd == 0 && !lineComment) {
                int end = text.indexOf('\n', i); if (end < 0) end = text.length(); String line = text.substring(i, end).trim();
                if (line.matches("(?i)^DELIMITER\\b.*")) {
                    if (!mysql || hasSql(current.toString())) throw new IllegalArgumentException("DELIMITER 只能用于 MySQL 语句之间");
                    String[] parts = line.split("\\s+"); if (parts.length != 2 || !parts[1].matches("[^\\w\\s'\"`\\\\]{1,16}")) throw new IllegalArgumentException("DELIMITER 格式无效");
                    delimiter = parts[1]; current.setLength(0); i = end; continue;
                }
                if (oracle && "/".equals(line)) { add(statements, current.toString(), oracle); current.setLength(0); i = end; continue; }
                if (line.matches("(?i)^(?:\\\\.*|@.*|SOURCE\\s+.*|SPOOL\\s+.*|PROMPT(?:\\s+.*)?|WHENEVER\\s+.*|SET\\s+(?:SERVEROUTPUT|DEFINE|ECHO|FEEDBACK|PAGESIZE|LINESIZE)\\b.*)$")) throw new IllegalArgumentException("不支持 SQL*Plus、psql 或 mysql 客户端指令，请使用纯 SQL 脚本");
            }
            lineStart = false;
            if (lineComment) { current.append(ch); i++; if (ch == '\n') { lineComment = false; lineStart = true; } continue; }
            if (block > 0) {
                if (ch == '/' && next == '*' && postgres) { block++; current.append("/*"); i += 2; }
                else if (ch == '*' && next == '/') { block--; current.append("*/"); i += 2; }
                else { current.append(ch); i++; } continue;
            }
            if (oracleQuoteEnd != 0) {
                current.append(ch); i++;
                if (ch == oracleQuoteEnd && next == '\'') { current.append(next); i++; oracleQuoteEnd = 0; } continue;
            }
            if (dollar != null) { if (text.startsWith(dollar, i)) { current.append(dollar); i += dollar.length(); dollar = null; } else { current.append(ch); i++; } continue; }
            if (quote != 0) {
                current.append(ch); i++;
                if (ch == '\\' && (mysql || escapeQuote)) { if (i < text.length()) current.append(text.charAt(i++)); }
                else if (ch == quote) { if (next == quote) { current.append(next); i++; } else quote = 0; } continue;
            }
            if (ch == '-' && next == '-' && (!mysql || i + 2 >= text.length() || Character.isWhitespace(text.charAt(i + 2))) || mysql && ch == '#') { lineComment = true; current.append(ch); i++; continue; }
            if (ch == '/' && next == '*') { block = 1; current.append("/*"); i += 2; continue; }
            if (oracle && (ch == 'q' || ch == 'Q') && next == '\'' && i + 2 < text.length()) {
                char opener = text.charAt(i + 2); int position = "[{(<".indexOf(opener); oracleQuoteEnd = position < 0 ? opener : "]})>".charAt(position);
                current.append(text, i, i + 3); i += 3; continue;
            }
            if (ch == '\'' || ch == '"' || mysql && ch == '`') { escapeQuote = postgres && ch == '\'' && i > 0 && (text.charAt(i - 1) == 'e' || text.charAt(i - 1) == 'E') && (i < 2 || !Character.isJavaIdentifierPart(text.charAt(i - 2))); quote = ch; current.append(ch); i++; continue; }
            if (postgres && ch == '$') {
                Matcher match = Pattern.compile("\\$(?:[A-Za-z_][A-Za-z_0-9]*)?\\$").matcher(text.substring(i));
                if (match.lookingAt()) { dollar = match.group(); current.append(dollar); i += dollar.length(); continue; }
            }
            if (text.startsWith(delimiter, i) && !(oracle && oracleBlock(current.toString()))) {
                add(statements, current.toString(), oracle); current.setLength(0); i += delimiter.length(); continue;
            }
            current.append(ch); i++; if (ch == '\n') lineStart = true;
        }
        if (quote != 0 || block > 0 || dollar != null || oracleQuoteEnd != 0) throw new IllegalArgumentException("SQL 字符串、注释或过程块未闭合");
        add(statements, current.toString(), oracle);
        if (statements.isEmpty()) throw new IllegalArgumentException("脚本中没有可执行 SQL");
        for (String sql : statements) {
            String normalized = stripComments(sql).trim();
            if (normalized.matches("(?is)^COPY\\b.*\\bFROM\\s+STDIN\\b.*")) throw new IllegalArgumentException("不支持 COPY FROM STDIN，请使用 INSERT 或数据库可访问的服务器文件");
        }
        return statements;
    }
    private static boolean oracleBlock(String value) {
        return stripComments(value).trim().matches("(?is)^(?:DECLARE\\b|BEGIN\\b|CREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:(?:EDITIONABLE|NONEDITIONABLE)\\s+)?(?:PROCEDURE|FUNCTION|PACKAGE|TRIGGER|TYPE)\\b).*" );
    }
    private static boolean hasSql(String sql) { return !stripComments(sql).trim().isEmpty(); }
    private static String stripComments(String value) { return value.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)--[^\\n]*|#[^\\n]*", " "); }
    private static void add(List<String> statements, String value, boolean oracle) {
        String sql = value.trim(); if (!hasSql(sql)) return;
        if (oracle && !oracleBlock(sql)) sql = sql.replaceFirst(";\\s*$", "");
        statements.add(sql);
    }
}
