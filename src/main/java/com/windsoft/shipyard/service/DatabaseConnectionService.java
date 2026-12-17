package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.DatabaseModels.ConnectionInput;
import com.windsoft.shipyard.dto.DatabaseModels.ConnectionView;
import com.windsoft.shipyard.dto.DatabaseModels.SchemaView;
import com.windsoft.shipyard.dto.DatabaseModels.DatabaseView;
import java.security.*;
import java.sql.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import lombok.Data;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 独立 JDBC 连接配置与 AES-GCM 密码存储，不接入平台业务数据源
 */
@Service
public class DatabaseConnectionService {
    private final ConsoleRelationalStore store;
    private final SecureRandom random = new SecureRandom();
    private byte[] encryptionKey;
    private Settings settings;

    /** 创建数据库连接仓库。
     * @param store 数据库关系存储
     */
    public DatabaseConnectionService(ConsoleRelationalStore store) {
        this.store = store;
    }

    /** 列出已配置连接，不返回密码或加密材料。
     * @return 连接摘要
     */
    public synchronized List<ConnectionView> list() {
        load();
        List<ConnectionView> result = new ArrayList<>();
        for (Definition definition : settings.connections.values()) result.add(view(definition));
        return result;
    }

    /** 新增或修改连接并加密凭据。
     * @param id 修改目标，新建时为空
     * @param input 编辑值
     * @return 脱敏后的连接
     * @throws IllegalArgumentException 参数无效或连接不存在
     */
    public synchronized ConnectionView save(String id, ConnectionInput input) {
        load();
        if (id == null && settings.connections.size() >= 100) throw new IllegalArgumentException("最多配置 100 个数据库连接");
        Definition definition = validate(input);
        definition.id = id == null ? UUID.randomUUID().toString() : require(id).id;
        String old = id == null ? null : require(id).encryptedPassword;
        definition.encryptedPassword = input.isClearPassword() ? null
                : input.getPassword() == null || input.getPassword().isEmpty() ? old : encrypt(input.getPassword());
        Settings next = new Settings(); next.connections.putAll(settings.connections);
        next.connections.put(definition.id, definition); store.saveConnections(next); settings = next;
        return view(definition);
    }

    /** 删除连接，不影响目标数据库。
     * @param id 连接标识
     * @throws IllegalArgumentException 连接不存在
     */
    public synchronized void delete(String id) {
        load(); require(id);
        Settings next = new Settings(); next.connections.putAll(settings.connections); next.connections.remove(id);
        store.saveConnections(next); settings = next;
    }

    /** 读取内部连接快照，密文不通过接口返回。
     * @param id 连接标识
     * @return 内部连接定义
     * @throws IllegalArgumentException 连接不存在
     */
    public synchronized Definition definition(String id) { load(); return require(id); }

    /** 使用当前连接参数创建独立 JDBC 连接。
     * @param definition 已校验连接
     * @return 调用方必须关闭的连接
     * @throws SQLException 驱动连接失败
     */
    public Connection open(Definition definition) throws SQLException {
        String password;
        synchronized (this) { load(); password = decrypt(definition.encryptedPassword); }
        return connect(definition, password);
    }

    /** 测试未保存的输入或沿用现有密码，不持久化配置。
     * @param id 已保存连接标识，可为空
     * @param input 输入参数
     * @return 数据库产品与版本
     * @throws IllegalArgumentException 无法连接或输入无效
     */
    public Map<String, String> test(String id, ConnectionInput input) {
        Definition definition = validate(input);
        String password;
        synchronized (this) {
            load();
            password = input.isClearPassword() ? "" : input.getPassword();
            if ((password == null || password.isEmpty()) && !input.isClearPassword() && id != null) password = decrypt(require(id).encryptedPassword);
        }
        synchronized (this) { definition.encryptedPassword = password == null || password.isEmpty() ? null : encrypt(password); }
        try (Connection connection = connect(definition, password)) {
            Map<String, String> result = new LinkedHashMap<>();
            result.put("product", connection.getMetaData().getDatabaseProductName());
            result.put("version", connection.getMetaData().getDatabaseProductVersion());
            return result;
        } catch (SQLException exception) { throw new IllegalArgumentException(safeError(definition, exception), exception); }
    }

    /** 查询指定数据源可见的 Schema，不更改数据库内容。
     * @param id 已保存的数据源标识
     * @return 可见 Schema 与默认上下文，MySQL 返回 database 列表
     * @throws IllegalArgumentException 连接失败或 Schema 数量超过安全上限
     */
    public SchemaView schemas(String id) {
        Definition definition = definition(id);
        try (Connection connection = open(definition)) {
            return readSchemas(connection, definition);
        } catch (SQLException exception) {
            throw new IllegalArgumentException(safeError(definition, exception), exception);
        }
    }

    /** 选择本次 PostgreSQL 会话的数据库，不修改已保存的数据源。
     * @param definition 已保存的连接快照
     * @param database 目标数据库，空值使用已保存默认值
     * @return 独立的目标连接快照，默认目标返回原快照
     * @throws IllegalArgumentException 非 PostgreSQL 切库或名称无效
     */
    public Definition targetDatabase(Definition definition, String database) {
        if (database == null || database.isEmpty() || database.equals(definition.getDatabase())) return definition;
        if (!"POSTGRESQL".equals(definition.getType())) throw new IllegalArgumentException("仅 PostgreSQL 支持独立选择数据库，请使用对应的 Schema 选择器");
        if (database.length() > 128 || database.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("数据库名称无效");
        Definition target = new Definition();
        target.setId(definition.getId()); target.setName(definition.getName()); target.setType(definition.getType());
        target.setHost(definition.getHost()); target.setPort(definition.getPort()); target.setDatabase(database);
        target.setUsername(definition.getUsername()); target.setEncryptedPassword(definition.getEncryptedPassword());
        target.setSslMode(definition.getSslMode()); target.setOracleMode(definition.getOracleMode());
        return target;
    }

    /** 查询当前 PostgreSQL 账号有 CONNECT 权限且允许连接的非模板数据库。
     * @param id 已保存的数据源标识
     * @return 可连接数据库及连接的实际默认数据库
     * @throws IllegalArgumentException 类型不支持或数据库请求失败
     */
    public DatabaseView databases(String id) {
        Definition definition = definition(id);
        if (!"POSTGRESQL".equals(definition.getType())) throw new IllegalArgumentException("该数据源不需要独立选择数据库");
        try (Connection connection = open(definition); Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(10); statement.setMaxRows(2049);
            DatabaseView view = new DatabaseView();
            try (ResultSet rows = statement.executeQuery("SELECT datname FROM pg_database WHERE datallowconn AND NOT datistemplate AND has_database_privilege(oid, 'CONNECT') ORDER BY datname")) {
                while (rows.next()) {
                    String name = rows.getString(1);
                    if (name != null && !name.isEmpty()) view.getDatabases().add(name);
                    if (view.getDatabases().size() > 2048) throw new SQLException("数据库数量超过 2048，请使用权限更小的数据源账号");
                }
            }
            view.setDefaultDatabase(connection.getCatalog());
            return view;
        } catch (SQLException exception) { throw new IllegalArgumentException(safeError(definition, exception), exception); }
    }

    /** 使用目标数据库的新连接读取 Schema，不能使用 setCatalog 模拟 PostgreSQL 切库。
     * @param id 已保存的数据源标识
     * @param database 本次选择的数据库，空值沿用默认值
     * @return 目标数据库的可见 Schema 与实际数据库名
     * @throws IllegalArgumentException 目标无效或数据库请求失败
     */
    public SchemaView schemas(String id, String database) {
        if (database == null || database.isEmpty()) return schemas(id);
        Definition target = targetDatabase(definition(id), database);
        try (Connection connection = open(target)) { return readSchemas(connection, target); }
        catch (SQLException exception) { throw new IllegalArgumentException(safeError(target, exception), exception); }
    }

    /** 为执行连接设置已验证的 Schema，只作用于本次 JDBC 会话。
     * @param connection 当前 SQL 执行连接
     * @param definition 数据源定义
     * @param schema 用户选择的 Schema，旧客户端空值保留连接默认值
     * @throws SQLException Schema 不可见、失效或会话切换失败
     */
    public void applySchema(Connection connection, Definition definition, String schema) throws SQLException {
        if (schema == null || schema.isEmpty()) return;
        if (schema.length() > 256 || schema.indexOf(0) >= 0 || !readSchemas(connection, definition).getSchemas().contains(schema)) {
            throw new SQLException("所选 Schema 不存在或当前账号不可见，请刷新 Schema 后重试");
        }
        if ("MYSQL".equals(definition.getType())) connection.setCatalog(schema);
        else if ("POSTGRESQL".equals(definition.getType())) connection.setSchema(schema);
        else try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(10);
            statement.execute("ALTER SESSION SET CURRENT_SCHEMA = \"" + schema.replace("\"", "\"\"") + "\"");
        }
    }

    private SchemaView readSchemas(Connection connection, Definition definition) throws SQLException {
        SchemaView view = new SchemaView();
        String type = definition.getType();
        String query = "MYSQL".equals(type) ? "SHOW DATABASES" : "POSTGRESQL".equals(type)
                ? "SELECT schema_name FROM information_schema.schemata ORDER BY schema_name"
                : "SELECT username FROM all_users ORDER BY username";
        String current;
        if ("MYSQL".equals(type)) current = connection.getCatalog();
        else if ("POSTGRESQL".equals(type)) current = connection.getSchema();
        else try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(10);
            try (ResultSet result = statement.executeQuery("SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM dual")) {
                current = result.next() ? result.getString(1) : null;
            }
        }
        SortedSet<String> names = new TreeSet<>();
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(10); statement.setMaxRows(2049);
            try (ResultSet result = statement.executeQuery(query)) {
                while (result.next()) {
                    String name = result.getString(1);
                    if (name != null && !name.isEmpty()) names.add(name);
                    if (names.size() > 2048) throw new SQLException("Schema 数量超过 2048，请使用权限更小的数据源账号");
                }
            }
        }
        if (current != null && !current.isEmpty()) names.add(current);
        view.setDatabase(connection.getCatalog());
        view.setSchemas(new ArrayList<>(names));
        view.setDefaultSchema(current != null && names.contains(current) ? current : names.isEmpty() ? "" : names.first());
        return view;
    }

    /** 脱敏驱动错误，禁止泄漏密码和完整 JDBC URL。
     * @param definition 连接定义
     * @param exception 驱动错误
     * @return 可展示的错误摘要
     */
    public synchronized String safeError(Definition definition, SQLException exception) {
        String message = exception.getMessage() == null ? "数据库请求失败" : exception.getMessage();
        String password = decrypt(definition.encryptedPassword);
        if (!password.isEmpty()) message = message.replace(password, "***");
        message = message.replaceAll("(?i)jdbc:[^\\s]+", "[JDBC]").replaceAll("(?i)(password|pwd)\\s*[=:]\\s*[^\\s,;]+", "$1=***");
        return message.substring(0, Math.min(message.length(), 1200));
    }

    private Connection connect(Definition definition, String password) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", definition.username); properties.setProperty("password", password == null ? "" : password);
        String host = definition.host.contains(":") ? "[" + definition.host + "]" : definition.host;
        String url;
        if ("MYSQL".equals(definition.type)) {
            url = "jdbc:mysql://" + host + ":" + definition.port + "/" + definition.database;
            properties.setProperty("connectTimeout", "10000"); properties.setProperty("socketTimeout", "310000");
            properties.setProperty("sslMode", "VERIFY_FULL".equals(definition.sslMode) ? "VERIFY_IDENTITY" : definition.sslMode);
            properties.setProperty("allowLoadLocalInfile", "false"); properties.setProperty("allowUrlInLocalInfile", "false");
            properties.setProperty("autoDeserialize", "false"); properties.setProperty("allowMultiQueries", "false");
        } else if ("POSTGRESQL".equals(definition.type)) {
            url = "jdbc:postgresql://" + host + ":" + definition.port + "/" + encodeDatabase(definition.database);
            properties.setProperty("connectTimeout", "10"); properties.setProperty("socketTimeout", "310");
            properties.setProperty("sslmode", "VERIFY_FULL".equals(definition.sslMode) ? "verify-full" : "REQUIRED".equals(definition.sslMode) ? "require" : "DISABLED".equals(definition.sslMode) ? "disable" : "prefer");
        } else {
            boolean tls = "REQUIRED".equals(definition.sslMode) || "VERIFY_FULL".equals(definition.sslMode);
            url = "SID".equals(definition.oracleMode) ? "jdbc:oracle:thin:@" + host + ":" + definition.port + ":" + definition.database
                    : "jdbc:oracle:thin:@" + (tls ? "tcps" : "tcp") + "://" + host + ":" + definition.port + "/" + definition.database;
            properties.setProperty("oracle.net.CONNECT_TIMEOUT", "10000"); properties.setProperty("oracle.jdbc.ReadTimeout", "310000");
            properties.setProperty("oracle.net.ssl_server_dn_match", "VERIFY_FULL".equals(definition.sslMode) ? "true" : "false");
        }
        return DriverManager.getConnection(url, properties);
    }

    private String encodeDatabase(String database) {
        try { return java.net.URLEncoder.encode(database, "UTF-8").replace("+", "%20"); }
        catch (java.io.UnsupportedEncodingException exception) { throw new IllegalStateException("UTF-8 编码不可用", exception); }
    }

    private Definition validate(ConnectionInput input) {
        if (input == null) throw new IllegalArgumentException("请填写连接配置");
        Definition definition = new Definition();
        definition.name = required(input.getName(), "连接名称", 80);
        definition.type = required(input.getType(), "数据库类型", 16).toUpperCase(Locale.ROOT);
        if (!Arrays.asList("MYSQL", "POSTGRESQL", "ORACLE").contains(definition.type)) throw new IllegalArgumentException("仅支持 MySQL、PostgreSQL、Oracle");
        definition.host = required(input.getHost(), "主机", 253);
        if (!definition.host.matches("[a-zA-Z0-9_.:%-]+") || definition.host.contains("%")) throw new IllegalArgumentException("主机应填写 IP 或域名，不是 JDBC URL");
        definition.port = input.getPort(); if (definition.port < 1 || definition.port > 65535) throw new IllegalArgumentException("端口范围为 1–65535");
        definition.database = required(input.getDatabase(), "数据库 / 服务名", 128);
        if (!definition.database.matches("[\\p{L}\\p{N}_.#$-]+")) throw new IllegalArgumentException("数据库 / 服务名包含不支持的字符");
        definition.username = required(input.getUsername(), "用户名", 128);
        definition.oracleMode = input.getOracleMode() == null ? "SERVICE" : input.getOracleMode();
        if (!Arrays.asList("SERVICE", "SID").contains(definition.oracleMode)) throw new IllegalArgumentException("Oracle 标识类型无效");
        definition.sslMode = input.getSslMode() == null ? "PREFERRED" : input.getSslMode();
        if (!Arrays.asList("DISABLED", "PREFERRED", "REQUIRED", "VERIFY_FULL").contains(definition.sslMode)) throw new IllegalArgumentException("TLS 模式无效");
        if ("ORACLE".equals(definition.type) && "SID".equals(definition.oracleMode) && !"DISABLED".equals(definition.sslMode)) throw new IllegalArgumentException("Oracle SID 连接请选择禁用 TLS；TCPS 请使用服务名");
        if (input.getPassword() != null && input.getPassword().length() > 4096) throw new IllegalArgumentException("密码过长");
        return definition;
    }
    private String required(String value, String label, int max) {
        if (value == null || value.trim().isEmpty() || value.length() > max || value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException(label + "不能为空且不能包含控制字符");
        return value.trim();
    }
    private Definition require(String id) { Definition d = settings.connections.get(id); if (d == null) throw new IllegalArgumentException("数据库连接不存在"); return d; }
    private ConnectionView view(Definition d) {
        ConnectionView v = new ConnectionView(); v.setId(d.id); v.setName(d.name); v.setType(d.type); v.setHost(d.host); v.setPort(d.port);
        v.setDatabase(d.database); v.setUsername(d.username); v.setSslMode(d.sslMode); v.setOracleMode(d.oracleMode); v.setPasswordSet(d.encryptedPassword != null); return v;
    }
    private void load() {
        if (settings != null) return;
        Settings loaded = store.loadConnections();
        if (loaded.connections == null || loaded.version != 1) throw new IllegalStateException("数据库连接配置损坏或版本不支持");
        byte[] keyBytes;
        KeyMaterial storedKey = store.loadKey();
        if (storedKey != null) keyBytes = Base64.getDecoder().decode(storedKey.key);
        else {
            if (loaded.connections.values().stream().anyMatch(d -> d.encryptedPassword != null)) throw new IllegalStateException("数据库凭据密钥缺失，请恢复数据库密钥记录");
            keyBytes = new byte[32]; random.nextBytes(keyBytes); KeyMaterial key = new KeyMaterial(); key.key = Base64.getEncoder().encodeToString(keyBytes); store.saveKey(key);
        }
        if (keyBytes.length != 32) throw new IllegalStateException("数据库凭据密钥格式无效");
        encryptionKey = keyBytes; settings = loaded;
    }
    private String encrypt(String plain) {
        try {
            byte[] nonce = new byte[12]; random.nextBytes(nonce); Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"), new GCMParameterSpec(128, nonce));
            byte[] bytes = cipher.doFinal(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8)); byte[] combined = new byte[12 + bytes.length];
            System.arraycopy(nonce, 0, combined, 0, 12); System.arraycopy(bytes, 0, combined, 12, bytes.length); return Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException exception) { throw new IllegalStateException("数据库密码加密失败", exception); }
    }
    private String decrypt(String encrypted) {
        if (encrypted == null) return "";
        try {
            byte[] bytes = Base64.getDecoder().decode(encrypted); Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"), new GCMParameterSpec(128, Arrays.copyOf(bytes, 12)));
            return new String(cipher.doFinal(Arrays.copyOfRange(bytes, 12, bytes.length)), java.nio.charset.StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) { throw new IllegalStateException("数据库密码无法解密，请检查数据库密钥记录", exception); }
    }
    /** 持久化数据，仅在服务端数据库内部使用。 */
    @Data
    public static class Settings { private int version = 1; private Map<String, Definition> connections = new LinkedHashMap<>(); }
    /** 内部连接定义。 */
    @Data
    public static class Definition { private String id, name, type, host, database, username, encryptedPassword, sslMode, oracleMode; private int port; }
    /** 服务器加密密钥，存放在数据库内部且不返回接口。 */
    @Data
    public static class KeyMaterial { private String key; }
}
