package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-12-03
 * @description Java 8 独立平台迁移入口，复用内置 SQLite 驱动和启动脚本
 */
public final class PlatformMigrationCli {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path NULL = Paths.get("/dev/null");
    private static final Set<String> OVERRIDDEN = new HashSet<>(Arrays.asList("server.port", "server.address",
            "spring.datasource.url", "app.upload-dir", "app.resource-root", "app.dependency-repository.settings-file"));
    private final Map<String, String> options;
    private final Path source, target, packageFile;
    private final String requestId;
    private Path launcher;
    private RunningInstance old;
    private boolean managed;
    private int oldPort, accessPort, servicePort;
    private String mode;
    private Dbx dbx;

    /**
     * 使用 PropertiesLauncher 执行迁移。
     * @param args 源目录、目标目录、更新包及可选启动参数
     */
    public static void main(String[] args) {
        PlatformMigrationCli migration = null;
        try {
            Map<String, String> options = new LinkedHashMap<>();
            Set<String> allowed = new HashSet<>(Arrays.asList("--source", "--target", "--jar", "--mode",
                    "--access-port", "--service-port", "--pid", "--request-id"));
            for (int i = 0; i < args.length; i += 2) {
                if (i + 1 >= args.length || !allowed.contains(args[i])) throw new IllegalArgumentException("参数无效：" + args[i]);
                options.put(args[i], args[i + 1]);
            }
            migration = new PlatformMigrationCli(options);
            migration.execute();
        } catch (Exception ex) {
            System.err.println("迁移失败：" + ex.getMessage());
            if (migration != null) {
                try { migration.state(migration.source, "FAILED", ex.getMessage()); }
                catch (Exception ignored) { System.err.println("无法写入迁移状态文件"); }
            }
            System.exit(1);
        }
    }

    private PlatformMigrationCli(Map<String, String> options) throws IOException {
        this.options = options;
        source = Paths.get(required("--source")).toRealPath();
        Path requested = Paths.get(required("--target")).normalize();
        if (!requested.isAbsolute() || requested.getParent() == null || requested.toString().chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("目标须为有效绝对目录");
        target = requested.getParent().toRealPath().resolve(requested.getFileName());
        if (target.startsWith(source) || source.startsWith(target) || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("目标须为尚不存在且与源目录互不包含的目录");
        requestId = options.get("--request-id");
        if (requestId != null && !requestId.matches("[0-9a-f-]{36}")) throw new IllegalArgumentException("迁移任务标识无效");
        packageFile = Paths.get(required("--jar")).toRealPath();
    }

    private String required(String key) {
        String value = options.get(key);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("缺少参数 " + key);
        return value;
    }

    private void execute() throws Exception {
        Path updates = source.resolve("updates");
        Files.createDirectories(updates);
        try (FileChannel channel = FileChannel.open(updates.resolve("directory-migration.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE); FileLock lock = channel.tryLock()) {
            if (lock == null) throw new IllegalStateException("已有工作目录迁移任务");
            if (Files.exists(updates.resolve("migrated-to"))) throw new IllegalStateException("源实例已迁移");
            migrate();
        }
    }

    private void migrate() throws Exception {
        launcher = source.resolve("bin/shipyard.sh");
        managed = Files.isRegularFile(launcher) && Files.isRegularFile(source.resolve("conf/launch.conf"));
        old = identify();
        if (!managed && packageFile.equals(old.jar)) throw new IllegalArgumentException("请保留旧 JAR 并指定独立新版 JAR");
        oldPort = Integer.parseInt(old.setting("server.port", "SERVER_PORT", old.env.getOrDefault("SHIPYARD_BACKEND_PORT", "8210")));
        int oldAccess = Integer.parseInt(old.env.getOrDefault("SHIPYARD_PUBLIC_PORT", Integer.toString(oldPort)));
        mode = options.getOrDefault("--mode", old.env.getOrDefault("SHIPYARD_DEPLOY_MODE", "direct"));
        accessPort = Integer.parseInt(options.getOrDefault("--access-port", Integer.toString(oldAccess)));
        servicePort = Integer.parseInt(options.getOrDefault("--service-port", Integer.toString("direct".equals(mode) ? accessPort : oldPort)));
        if (!("direct".equals(mode) || "nginx".equals(mode)) || accessPort < 1 || accessPort > 65535 || servicePort < 1 || servicePort > 65535 || "direct".equals(mode) != (accessPort == servicePort)) throw new IllegalArgumentException("端口或模式无效");
        if ("nginx".equals(mode)) run(old.env, "docker", "image", "inspect", old.env.getOrDefault("SHIPYARD_NGINX_IMAGE", "nginx:stable-alpine"));
        String dbUrl = old.setting("spring.datasource.url", "SPRING_DATASOURCE_URL", "jdbc:sqlite:" + old.env.getOrDefault("QUICK_DEPLOY_DB_PATH", "db/deploy.db"));
        if (!dbUrl.startsWith("jdbc:sqlite:") || dbUrl.contains("?") || dbUrl.startsWith("jdbc:sqlite:file:")) throw new IllegalArgumentException("迁移需要标准 SQLite 文件路径");
        Path db = old.cwd.resolve(dbUrl.substring("jdbc:sqlite:".length())).toRealPath();
        if (!Files.isRegularFile(db)) throw new IllegalArgumentException("未找到源 SQLite 数据库");
        Path uploads = old.cwd.resolve(old.setting("app.upload-dir", "QUICK_DEPLOY_UPLOAD_DIR", "uploads")).normalize();
        Path resources = old.cwd.resolve(old.setting("app.resource-root", "SHIPYARD_RESOURCE_ROOT", old.cwd.toString())).normalize();
        Path nextDb = db.startsWith(source) ? rebase(db) : target.resolve("db/deploy.db");
        Path nextUploads = rebase(uploads), nextResources = rebase(resources);
        Path policyPath = old.cwd.resolve(old.setting("app.dependency-repository.settings-file", "APP_DEPENDENCY_REPOSITORY_SETTINGS_FILE", resources.resolve("db/dependency-repository.json").toString())).normalize();
        Path nextPolicy = rebase(policyPath);
        JsonNode policy = Files.isRegularFile(policyPath) ? JSON.readTree(policyPath.toFile()) : null;
        Path repository = policy != null && !policy.path("directory").asText().isEmpty() ? Paths.get(policy.path("directory").asText()).normalize() : null;
        Path nextRepository = repository == null ? null : rebase(repository);
        if (repository != null && !repository.equals(nextRepository) && nextPolicy.equals(policyPath)) nextPolicy = target.resolve("db/dependency-repository.json");
        dbx = detectDbx();
        boolean stopped = false, created = false;
        try {
            state(source, "RUNNING", "正在停止源实例并复制工作目录");
            if (requestId != null) Thread.sleep(1500);
            stopSource();
            stopped = true;
            if (dbx != null) dbx.stop();
            Files.createDirectory(target);
            created = true;
            run(null, "cp", "-a", "--", source.toString() + "/.", target.toString() + "/");
            for (String directory : Arrays.asList("app", "bin", "conf", "logs", "run", "updates")) {
                Path path = target.resolve(directory);
                if (Files.isSymbolicLink(path)) throw new IOException("运行目录不能使用符号链接：" + directory);
                Files.createDirectories(path);
            }
            for (String name : Arrays.asList("run/shipyard.pid", "run/instance", "run/launcher.lock", "updates/next-launch.conf", "bin/shipyard.sh", "app/shipyard-server.jar", "conf/launch.conf", "conf/migrated.env")) Files.deleteIfExists(target.resolve(name));
            Path nextLauncher = target.resolve("bin/shipyard.sh");
            try (InputStream resource = PlatformMigrationCli.class.getResourceAsStream("/runtime/shipyard.sh")) {
                if (resource == null) throw new IOException("新版 JAR 缺少启动脚本");
                Files.copy(resource, nextLauncher);
            }
            Files.setPosixFilePermissions(nextLauncher, PosixFilePermissions.fromString("rwxr-x---"));
            Files.copy(packageFile, target.resolve("app/shipyard-server.jar"), StandardCopyOption.COPY_ATTRIBUTES);
            if (!db.startsWith(source)) copyDatabase(db, nextDb);
            if (!Files.isRegularFile(nextDb) || !nextDb.toRealPath().equals(nextDb)) throw new IOException("目标 SQLite 路径无效");
            relocateDatabase(nextDb, new Path[][] {{resources.resolve("artifact"), nextResources.resolve("artifact")}, {uploads, nextUploads}, {source, target}});
            if (repository != null && !repository.equals(nextRepository)) {
                ((ObjectNode) policy).put("directory", nextRepository.toString());
                Files.createDirectories(nextPolicy.getParent());
                if (Files.isSymbolicLink(nextPolicy)) throw new IOException("目标仓库策略文件不能使用符号链接");
                JSON.writeValue(nextPolicy.toFile(), policy);
            }
            writeEnvironment(nextPolicy);
            write(target.resolve("conf/launch.conf"), "mode=" + mode + "\naccess_port=" + accessPort + "\nservice_port=" + servicePort + "\ndb_path=" + nextDb + "\nupload_path=" + nextUploads + "\nresource_root=" + nextResources + "\n");
            if (dbx != null) dbx.switchToTarget();
            state(target, "RUNNING", "正在启动目标实例并检查访问入口");
            launch(nextLauncher, "start", target);
            state(target, "SUCCESS", "迁移完成，当前工作目录 " + target + "，访问端口 " + accessPort);
            write(source.resolve("updates/migrated-to"), target + "\n");
            state(source, "SUCCESS", "目标实例已通过健康检查：" + target);
            if (dbx != null) dbx.commit();
        } catch (Exception failure) {
            if (!stopped) throw failure;
            Files.deleteIfExists(source.resolve("updates/migrated-to"));
            try {
                if (created && Files.exists(target.resolve("run/shipyard.pid"))) launch(target.resolve("bin/shipyard.sh"), "stop", target);
                if (dbx != null) dbx.rollback();
                if (managed) launch(launcher, "start", source);
                else restoreLegacy();
            } catch (Exception rollback) {
                throw new IOException("新入口启动失败且旧入口恢复失败：" + failure.getMessage() + " / " + rollback.getMessage(), rollback);
            }
            throw new IOException("已恢复旧入口，目标目录保留供检查：" + failure.getMessage(), failure);
        }
    }

    private Path rebase(Path path) { return path.startsWith(source) ? target.resolve(source.relativize(path)) : path; }

    private RunningInstance identify() throws IOException {
        String selected = options.get("--pid");
        if (managed) selected = read(source.resolve("run/shipyard.pid")).trim();
        List<RunningInstance> found = new ArrayList<>();
        try (DirectoryStream<Path> processes = Files.newDirectoryStream(Paths.get("/proc"))) {
            for (Path process : processes) {
                String pid = process.getFileName().toString();
                if (!pid.matches("[0-9]+") || selected != null && !selected.equals(pid)) continue;
                try {
                    List<String> argv = nul(process.resolve("cmdline"));
                    int position = argv.indexOf("-jar");
                    if (position < 1 || position + 1 >= argv.size() || !Paths.get(argv.get(0)).getFileName().toString().startsWith("java")) continue;
                    Path cwd = process.resolve("cwd").toRealPath();
                    Path jar = cwd.resolve(argv.get(position + 1)).toRealPath();
                    if (jar.startsWith(source) && (managed || source.equals(cwd) || selected != null)) {
                        Map<String, String> env = new LinkedHashMap<>();
                        for (String item : nul(process.resolve("environ"))) {
                            int split = item.indexOf('=');
                            if (split > 0) env.put(item.substring(0, split), item.substring(split + 1));
                        }
                        found.add(new RunningInstance(process, cwd, jar, argv, position, env));
                    }
                } catch (IOException | InvalidPathException ignored) { /* Process exited during enumeration. */ }
            }
        }
        if (found.size() != 1) throw new IllegalArgumentException("未找到唯一的旧平台 Java 进程，请核对源目录或指定 --pid");
        return found.get(0);
    }

    private void stopSource() throws Exception {
        if (managed) { launch(launcher, "stop", source); return; }
        if (!old.alive()) throw new IOException("旧平台进程已改变");
        run(null, "kill", "-TERM", old.proc.getFileName().toString());
        for (int i = 0; i < 150; i++) { if (!old.alive()) return; Thread.sleep(200); }
        throw new IOException("旧进程尚未停止");
    }

    private void restoreLegacy() throws Exception {
        ProcessBuilder builder = new ProcessBuilder(old.argv).directory(old.cwd.toFile());
        builder.environment().clear();
        builder.environment().putAll(old.env);
        Process child = builder.redirectInput(NULL.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(source.resolve("updates/directory-migration.log").toFile())).start();
        for (int i = 0; i < 90 && child.isAlive(); i++) {
            if (probe("http://127.0.0.1:" + oldPort + "/api/v2/auth/session") != null) return;
            Thread.sleep(1000);
        }
        throw new IOException("旧进程恢复后未通过健康检查");
    }

    private void launch(Path script, String action, Path root) throws Exception {
        Files.createDirectories(root.resolve("logs"));
        ProcessBuilder builder = new ProcessBuilder("bash", script.toString(), action).directory(root.toFile());
        builder.environment().clear();
        builder.environment().putAll(old.env);
        builder.redirectInput(NULL.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(root.resolve("logs/launcher.log").toFile()));
        await(builder, 180);
    }

    private void writeEnvironment(Path policy) throws IOException {
        StringBuilder content = new StringBuilder();
        for (Map.Entry<String, String> entry : old.env.entrySet()) {
            String key = entry.getKey();
            if (key.matches("(?:SHIPYARD_|QUICK_DEPLOY_|SPRING_|APP_|SERVER_)[A-Za-z0-9_]+|JAVA_HOME|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|_JAVA_OPTIONS|PATH")
                    && !Arrays.asList("SPRING_DATASOURCE_URL", "APP_UPLOAD_DIR", "APP_RESOURCE_ROOT").contains(key)) {
                content.append("export ").append(key).append('=').append(quote(rebaseValue(entry.getValue()))).append('\n');
            }
        }
        content.append("JAVA_BIN=").append(quote(old.argv.get(0))).append('\n');
        content.append("SHIPYARD_MIGRATED_JAVA_OPTIONS=(").append(arguments(old.argv.subList(1, old.jarPosition), "-D")).append(")\n");
        content.append("SHIPYARD_MIGRATED_APP_ARGS=(").append(arguments(old.argv.subList(old.jarPosition + 2, old.argv.size()), "--")).append(")\n");
        content.append("export APP_DEPENDENCY_REPOSITORY_SETTINGS_FILE=").append(quote(policy.toString())).append('\n');
        content.append("unset SPRING_DATASOURCE_URL APP_UPLOAD_DIR APP_RESOURCE_ROOT\n");
        Path file = target.resolve("conf/migrated.env");
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        write(file, content.toString());
    }

    private String arguments(List<String> args, String prefix) {
        List<String> result = new ArrayList<>();
        for (String arg : args) {
            int split = arg.indexOf('=');
            String key = split < 0 ? arg : arg.substring(0, split);
            if (key.startsWith(prefix) && OVERRIDDEN.contains(key.substring(prefix.length()))) continue;
            result.add(quote(split < 0 ? arg : key + "=" + rebaseValue(arg.substring(split + 1))));
        }
        return String.join(" ", result);
    }

    private String rebaseValue(String value) {
        return value.equals(source.toString()) || value.startsWith(source + "/") ? target + value.substring(source.toString().length()) : value;
    }
    private static String quote(String value) { return "'" + value.replace("'", "'\"'\"'") + "'"; }

    private static void copyDatabase(Path db, Path next) throws IOException {
        Files.createDirectories(next.getParent());
        for (String suffix : Arrays.asList("", "-wal", "-journal")) {
            Path from = Paths.get(db + suffix);
            if (Files.isRegularFile(from)) Files.copy(from, Paths.get(next + suffix), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        }
        Files.deleteIfExists(Paths.get(next + "-shm"));
    }

    private static void relocateDatabase(Path database, Path[][] moves) throws Exception {
        Map<String, List<String>> columns = new LinkedHashMap<>();
        columns.put("uploaded_file", Arrays.asList("path"));
        columns.put("deploy_history", Arrays.asList("log_path"));
        columns.put("deploy_config", Arrays.asList("deploy_path", "working_directory", "command"));
        columns.put("console_work_directory", Arrays.asList("java_root", "python_root"));
        columns.put("console_runtime_binding", Arrays.asList("start_command"));
        columns.put("console_platform_default", Arrays.asList("upload_directory", "startup_command"));
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            connection.setAutoCommit(false);
            try {
                for (Map.Entry<String, List<String>> table : columns.entrySet()) {
                    Set<String> present = new HashSet<>();
                    try (Statement query = connection.createStatement(); ResultSet rows = query.executeQuery("PRAGMA table_info(" + table.getKey() + ")")) {
                        while (rows.next()) present.add(rows.getString("name"));
                    }
                    for (String column : table.getValue()) {
                        if (!present.contains(column)) continue;
                        for (Path[] move : moves) if (!move[0].equals(move[1])) rewriteColumn(connection, table.getKey(), column, move[0].toString(), move[1].toString());
                    }
                }
                connection.commit();
            } catch (Exception ex) { connection.rollback(); throw ex; }
        }
    }

    private static void rewriteColumn(Connection db, String table, String column, String before, String after) throws SQLException {
        boolean command = column.endsWith("command");
        Pattern token = Pattern.compile("(^|[\\s='\"])" + Pattern.quote(before) + "(?=/|[\\s'\"]|$)");
        Map<Long, String> changes = new LinkedHashMap<>();
        try (PreparedStatement query = db.prepareStatement("SELECT rowid, " + column + " FROM " + table + " WHERE instr(" + column + ", ?) > 0")) {
            query.setString(1, before);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String value = rows.getString(2), rewritten = value;
                    if (command) {
                        Matcher matcher = token.matcher(value);
                        StringBuffer buffer = new StringBuffer();
                        while (matcher.find()) matcher.appendReplacement(buffer, Matcher.quoteReplacement(matcher.group(1) + after));
                        rewritten = matcher.appendTail(buffer).toString();
                    } else if (value.equals(before) || value.startsWith(before + "/")) rewritten = after + value.substring(before.length());
                    if (!value.equals(rewritten)) changes.put(rows.getLong(1), rewritten);
                }
            }
        }
        try (PreparedStatement update = db.prepareStatement("UPDATE " + table + " SET " + column + "=? WHERE rowid=?")) {
            for (Map.Entry<Long, String> row : changes.entrySet()) {
                update.setString(1, row.getValue()); update.setLong(2, row.getKey()); update.addBatch();
            }
            update.executeBatch();
        }
    }

    private void state(Path root, String status, String message) throws IOException {
        System.out.println(message);
        if (requestId == null) return;
        Path file = root.resolve("updates/directory-migration.json");
        Path temp = Files.createTempFile(file.getParent(), ".directory-migration-", ".json");
        try {
            JSON.writeValue(temp.toFile(), JSON.createObjectNode().put("id", requestId).put("state", status).put("message", message).put("target", target.toString()));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temp); }
    }

    private static void write(Path file, String content) throws IOException { Files.write(file, content.getBytes(StandardCharsets.UTF_8)); }
    private static String read(Path path) throws IOException { return new String(Files.readAllBytes(path), StandardCharsets.UTF_8); }
    private static List<String> nul(Path path) throws IOException { return Arrays.stream(read(path).split("\u0000")).filter(s -> !s.isEmpty()).collect(Collectors.toList()); }

    private static void run(Map<String, String> environment, String... argv) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(argv).redirectInput(NULL.toFile()).redirectOutput(NULL.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        if (environment != null) { builder.environment().clear(); builder.environment().putAll(environment); }
        await(builder, "cp".equals(argv[0]) ? 86400 : 150);
    }

    private static void await(ProcessBuilder builder, int seconds) throws Exception {
        Process process = builder.start();
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IOException("执行超时：" + builder.command().get(0)); }
        if (process.exitValue() != 0) throw new IOException("执行失败：" + builder.command().get(0) + "，退出码 " + process.exitValue());
    }

    private static JsonNode probe(String url) {
        try {
            java.net.HttpURLConnection connection = (java.net.HttpURLConnection) new java.net.URL(url).openConnection(java.net.Proxy.NO_PROXY);
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            try (InputStream input = connection.getInputStream()) { return JSON.readTree(input); }
            finally { connection.disconnect(); }
        } catch (IOException ex) { return null; }
    }

    private static final class RunningInstance {
        final Path proc, cwd, jar;
        final List<String> argv;
        final int jarPosition;
        final Map<String, String> env;
        RunningInstance(Path proc, Path cwd, Path jar, List<String> argv, int jarPosition, Map<String, String> env) {
            this.proc = proc; this.cwd = cwd; this.jar = jar; this.argv = argv; this.jarPosition = jarPosition; this.env = env;
        }
        boolean alive() { try { return argv.equals(nul(proc.resolve("cmdline"))); } catch (IOException ex) { return false; } }
        String setting(String property, String variable, String fallback) {
            for (String prefix : Arrays.asList("--" + property + "=", "-D" + property + "=")) {
                for (String arg : argv) if (arg.startsWith(prefix)) return arg.substring(prefix.length());
            }
            return env.getOrDefault(variable, fallback);
        }
    }

    private Dbx detectDbx() throws Exception {
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder("docker", "container", "inspect", "--format", "{{json .}}", "shipyard-dbx").redirectErrorStream(true);
            builder.environment().clear(); builder.environment().putAll(old.env);
            process = builder.start();
        } catch (IOException absent) { return null; }
        java.util.concurrent.FutureTask<String> output = new java.util.concurrent.FutureTask<>(() -> {
            try (InputStream stream = process.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = stream.read(buffer)) >= 0) {
                    if (bytes.size() + count > 1024 * 1024) throw new IOException("Docker 元数据过大");
                    bytes.write(buffer, 0, count);
                }
                return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            }
        });
        Thread reader = new Thread(output, "migration-docker-inspect"); reader.setDaemon(true); reader.start();
        if (!process.waitFor(8, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IOException("无法确认 DBX 容器状态"); }
        String text = output.get(2, TimeUnit.SECONDS);
        if (process.exitValue() != 0) {
            if (text.contains("No such container") || text.contains("No such object")) return null;
            throw new IOException("无法确认 DBX 容器状态，请检查 Docker 连接");
        }
        JsonNode inspected = JSON.readTree(text);
        JsonNode labels = inspected.path("Config").path("Labels");
        if (!"true".equals(labels.path("io.shipyard.dbx.managed").asText()) || labels.path("io.shipyard.dbx.root").asText().isEmpty()) return null;
        Path data = Paths.get(labels.path("io.shipyard.dbx.root").asText()).toRealPath();
        return data.startsWith(source) ? new Dbx(inspected, rebase(data)) : null;
    }

    private final class Dbx {
        static final String NAME = "shipyard-dbx";
        final String id, image, reference, user, host, backup;
        final Path directory;
        final int port;
        final boolean running;
        boolean stopped, renamed, created;
        Dbx(JsonNode inspected, Path directory) {
            this.directory = directory;
            id = inspected.path("Id").asText(); image = inspected.path("Image").asText();
            JsonNode config = inspected.path("Config"); reference = config.path("Labels").path("io.shipyard.dbx.image").asText(); user = config.path("User").asText();
            running = inspected.path("State").path("Running").asBoolean(); backup = NAME + "-previous-" + id.substring(0, 12);
            JsonNode bindings = inspected.path("HostConfig").path("PortBindings").path("4224/tcp");
            if (bindings.size() != 1 || !user.matches("[0-9]+:[0-9]+")) throw new IllegalArgumentException("DBX 容器端口或用户配置无效");
            port = bindings.path(0).path("HostPort").asInt(); String specified = bindings.path(0).path("HostIp").asText(); host = specified.isEmpty() ? "0.0.0.0" : specified;
        }
        private void docker(String... args) throws Exception {
            List<String> command = new ArrayList<>(); command.add("docker"); command.addAll(Arrays.asList(args)); run(old.env, command.toArray(new String[0]));
        }
        void stop() throws Exception { if (running) { docker("stop", "--time", "90", id); stopped = true; } }
        void switchToTarget() throws Exception {
            String binding = host.contains(":") ? "[" + host + "]" : host;
            docker("rename", id, backup); renamed = true;
            docker("create", "--pull=never", "--name", NAME, "--restart", "unless-stopped", "--stop-timeout", "90", "--user", user,
                    "--label", "io.shipyard.dbx.managed=true", "--label", "io.shipyard.dbx.root=" + directory,
                    "--label", "io.shipyard.dbx.port=" + port, "--label", "io.shipyard.dbx.image=" + reference,
                    "-p", binding + ":" + port + ":4224", "--env-file", directory.resolve("dbx.env").toString(),
                    "-e", "DBX_DATA_DIR=/app/data", "-e", "DBX_BACKUP_ROOT=/app/backups", "-e", "HOME=/app/data",
                    "-e", "DBX_BIND_ADDR=0.0.0.0", "-e", "DBX_PORT=4224", "-e", "DBX_PUBLIC_BASE_PATH=/apps/dbx", "-e", "DBX_DISABLE_PASSWORD=false",
                    "-v", directory.resolve("data") + ":/app/data", "-v", directory.resolve("backups") + ":/app/backups", image);
            created = true;
            if (!running) return;
            docker("start", NAME);
            String probeHost = "::".equals(host) ? "[::1]" : "0.0.0.0".equals(host) ? "127.0.0.1" : binding;
            for (int i = 0; i < 30; i++) {
                JsonNode response = probe("http://" + probeHost + ":" + port + "/apps/dbx/api/auth/check");
                if (response != null && response.path("required").asBoolean()) return;
                Thread.sleep(1000);
            }
            throw new IOException("目标 DBX 容器未就绪");
        }
        void rollback() throws Exception { if (created) docker("rm", "-f", NAME); if (renamed) docker("rename", id, NAME); if (stopped) docker("start", id); }
        void commit() { try { docker("rm", id); } catch (Exception ex) { System.err.println("旧 DBX 容器已停止，可手动清理：" + backup); } }
    }
}
