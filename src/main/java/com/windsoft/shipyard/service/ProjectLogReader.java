package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectLogPage;
import com.windsoft.shipyard.dto.ProjectLogQuery;
import org.springframework.stereotype.Component;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 有界 UTF-8 文件日志时间查询，快照游标分页并保留堆栈行时间归属
 */
@Component
public class ProjectLogReader {
    private static final int SCAN_BYTES = 8 * 1024 * 1024;
    private static final int RESPONSE_BYTES = 64 * 1024;
    private static final int LINE_BYTES = 16 * 1024;
    private static final Pattern STAMP = Pattern.compile("^\\s*\\[?(\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d{1,9})?(?:Z|[+-]\\d{2}:?\\d{2})?)");
    private static final DateTimeFormatter LOCAL = new DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd'T'HH:mm:ss")
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd().toFormatter(java.util.Locale.ROOT).withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private final ObjectMapper mapper = new ObjectMapper();
    private final byte[] cursorKey = new byte[32];
    { new java.security.SecureRandom().nextBytes(cursorKey); }

    private String sign(String payload) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(cursorKey, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException ex) { throw new IllegalStateException("游标签名不可用", ex); }
    }


    /**
     * 校验时间窗口和 IANA 时区，最长七天。
     * @param query 时间查询条件
     * @throws IllegalArgumentException 参数不合法时抛出
     */
    public void validate(ProjectLogQuery query) {
        try {
            Instant since = OffsetDateTime.parse(query.getSince()).toInstant();
            Instant until = OffsetDateTime.parse(query.getUntil()).toInstant();
            ZoneId.of(query.getTimezone());
            if (!since.isBefore(until) || java.time.Duration.between(since, until).compareTo(java.time.Duration.ofDays(7)) > 0
                    || query.getLimit() < 1 || query.getLimit() > 500) {
                throw new IllegalArgumentException("时间窗口须大于零且不超过七天，limit 范围为 1 至 500");
            }
        } catch (java.time.DateTimeException | NullPointerException ex) {
            throw new IllegalArgumentException("since/until 必须是带偏移的 RFC3339 时间，timezone 必须是有效 IANA 时区", ex);
        }
    }

    /**
     * 只读取项目已绑定的普通文件，首个请求固定文件长度，后续追加不进入该次快照。
     * @param path 服务端配置的日志绝对路径
     * @param scope 项目唯一标识，避免跨项目复用游标
     * @param query 时间窗口及上一页游标
     * @return 日志行、扫描信息、警告与后续游标
     * @throws IllegalArgumentException 文件不可读、被轮转或游标失效时抛出
     */
    public ProjectLogPage file(String path, String scope, ProjectLogQuery query) {
        validate(query);
        Path file = Paths.get(path);
        if (!file.isAbsolute() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
            throw new IllegalArgumentException("日志来源必须为云端已配置的绝对路径普通文件，不能为链接");
        }
        try {
            Path normalized = file.toRealPath();
            BasicFileAttributes attrs = Files.readAttributes(normalized, BasicFileAttributes.class);
            String identity = String.valueOf(attrs.fileKey()) + ":" + attrs.creationTime().toMillis();
            String key = digest(scope + "|" + normalized + "|" + query.getSince() + "|" + query.getUntil() + "|" + query.getTimezone());
            long end = attrs.size();
            long offset = 0;
            Instant inherited = null;
            if (query.getCursor() != null && !query.getCursor().isEmpty()) {
                String[] parts = query.getCursor().split("\\.", -1);
                if (parts.length != 2 || !MessageDigest.isEqual(sign(parts[0]).getBytes(StandardCharsets.US_ASCII),
                        parts[1].getBytes(StandardCharsets.US_ASCII))) { throw new IllegalArgumentException("游标无效或服务已重启，请重新查询"); }
                Map<?, ?> cursor = mapper.readValue(Base64.getUrlDecoder().decode(parts[0]), Map.class);
                if (!key.equals(cursor.get("key")) || !identity.equals(cursor.get("identity"))) {
                    throw new IllegalArgumentException("日志已轮转或查询条件已改变，请清空游标重新查询");
                }
                end = ((Number) cursor.get("end")).longValue();
                offset = ((Number) cursor.get("offset")).longValue();
                if (offset < 0 || offset > end || end > attrs.size() || !prefix(normalized, end).equals(cursor.get("prefix"))) {
                    throw new IllegalArgumentException("日志已清空、覆盖或游标无效，请重新查询");
                }
                if (cursor.get("time") != null) { inherited = Instant.parse((String) cursor.get("time")); }
            }
            String prefix = prefix(normalized, end);
            ProjectLogPage page = empty("FILE", query);
            Instant since = OffsetDateTime.parse(query.getSince()).toInstant();
            Instant until = OffsetDateTime.parse(query.getUntil()).toInstant();
            long start = offset;
            int output = 0;
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(normalized, java.nio.file.StandardOpenOption.READ);
                    java.io.BufferedInputStream input = new java.io.BufferedInputStream(java.nio.channels.Channels.newInputStream(channel))) {
                channel.position(offset);
                long position = offset;
                while (position < end && position - start < SCAN_BYTES
                        && page.getLines().size() < query.getLimit() && output < RESPONSE_BYTES - LINE_BYTES) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    boolean cut = false;
                    int b;
                    while (position < end && (b = input.read()) != -1) {
                        position++;
                        if (b == '\n') { break; }
                        if (bytes.size() < LINE_BYTES) { bytes.write(b); } else { cut = true; }
                        if (position - start >= SCAN_BYTES) { cut = true; break; }
                    }
                    String text = new String(bytes.toByteArray(), StandardCharsets.UTF_8).replaceFirst("\\r$", "");
                    Instant parsed = timestamp(text, ZoneId.of(query.getTimezone()));
                    if (parsed != null) { inherited = parsed; }
                    // A timestamp-looking but invalid line must not inherit an unrelated timestamp.
                    else if (STAMP.matcher(text).find()) { inherited = null; }
                    if (inherited == null) { page.setUnparsedLines(page.getUnparsedLines() + 1); }
                    else if (!inherited.isBefore(since) && inherited.isBefore(until)) {
                        ProjectLogPage.Line line = new ProjectLogPage.Line();
                        line.setTimestamp(inherited.toString()); line.setContent(text);
                        line.setContinuation(parsed == null); line.setTruncated(cut);
                        page.getLines().add(line); output += bytes.size();
                    }
                    if (cut) { page.setTruncated(true); }
                }
                offset = position;
            }
            BasicFileAttributes after = Files.readAttributes(normalized, BasicFileAttributes.class);
            if (!identity.equals(String.valueOf(after.fileKey()) + ":" + after.creationTime().toMillis()) || after.size() < end || !prefix.equals(prefix(normalized, end))) {
                throw new IllegalArgumentException("读取期间日志已轮转或清空，请重新查询");
            }
            page.setScannedBytes(offset - start);
            if (offset < end) {
                Map<String, Object> cursor = new LinkedHashMap<>();
                cursor.put("key", key); cursor.put("identity", identity); cursor.put("end", end);
                cursor.put("offset", offset); cursor.put("prefix", prefix);
                cursor.put("time", inherited == null ? null : inherited.toString());
                String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(cursor));
                page.setNextCursor(payload + "." + sign(payload));
                page.getWarnings().add("本页未覆盖完整快照，须使用 nextCursor 继续读取后再作整体判断");
            }
            if (page.getUnparsedLines() > 0) { page.getWarnings().add("部分行无法归属时间，已排除，不能据此断言该时间范围无异常"); }
            if (page.isTruncated()) { page.getWarnings().add("超长日志行已截断，不能把结果视为完整原文"); }
            page.getWarnings().add("仅查询当前配置文件，不自动搜索历史轮转文件；查询结束后的新增日志不属于此快照");
            return page;
        } catch (IOException | ClassCastException ex) {
            throw new IllegalArgumentException("日志或游标不可读取，请检查文件权限并清空无效游标重试", ex);
        }
    }

    /**
     * 创建指定窗口的空结果。
     * @param source 日志来源类型
     * @param query 已校验查询
     * @return 带查询上下文的空分页
     */
    public ProjectLogPage empty(String source, ProjectLogQuery query) {
        ProjectLogPage page = new ProjectLogPage(); page.setSource(source);
        page.setSince(query.getSince()); page.setUntil(query.getUntil()); page.setTimezone(query.getTimezone());
        return page;
    }

    /**
     * 解析固定时间窗口内的有界容器输出，超限时要求缩小窗口而不是伪造完整性。
     * @param output Docker 已过滤时间窗口的原始输出
     * @param scope 容器归属项目标识
     * @param query 查询条件
     * @return 原始日志行与可能截断的明确提示
     * @throws IllegalArgumentException 容器查询携带不支持的文件游标时抛出
     */
    public ProjectLogPage text(String output, String scope, ProjectLogQuery query) {
        validate(query);
        if (query.getCursor() != null && !query.getCursor().isEmpty()) {
            throw new IllegalArgumentException("容器日志不支持文件快照游标，请缩小时间窗口继续读取");
        }
        try {
            Path temporary = Files.createTempFile("shipyard-log-query-", ".log");
            try {
                Files.write(temporary, output.getBytes(StandardCharsets.UTF_8));
                ProjectLogPage page = file(temporary.toString(), scope, query);
                page.setSource("CONTAINER");
                page.getWarnings().clear();
                if (page.getNextCursor() != null) {
                    page.setTruncated(true);
                    page.getWarnings().add("容器日志返回行数或字节上限已触发；请缩小时间窗口，不能据此作完整性判断");
                }
                page.setNextCursor(null);
                if (page.isTruncated() && page.getWarnings().isEmpty()) { page.getWarnings().add("容器日志存在超长行截断，不能视为完整原文"); }
                if (page.getUnparsedLines() > 0) { page.getWarnings().add("部分容器输出无可解析时间戳，已排除"); }
                return page;
            } finally { Files.deleteIfExists(temporary); }
        } catch (IOException ex) { throw new IllegalArgumentException("无法读取有界容器日志", ex); }
    }

    private String prefix(Path file, long end) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            byte[] bytes = new byte[(int) Math.min(512, end)]; input.readFully(bytes);
            return digest(Base64.getEncoder().encodeToString(bytes));
        }
    }

    private String digest(String value) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 不可用", ex); }
    }

    private Instant timestamp(String text, ZoneId zone) {
        Matcher match = STAMP.matcher(text);
        if (!match.find()) { return null; }
        String stamp = match.group(1).replace(' ', 'T').replace(',', '.');
        try {
            if (stamp.matches(".*[+-]\\d{4}$")) { stamp = stamp.substring(0, stamp.length() - 2) + ":" + stamp.substring(stamp.length() - 2); }
            if (stamp.endsWith("Z") || stamp.matches(".*[+-]\\d{2}:\\d{2}$")) { return OffsetDateTime.parse(stamp).toInstant(); }
            LocalDateTime local = LocalDateTime.parse(stamp, LOCAL);
            // Reject DST gaps/overlaps rather than silently assigning an incorrect offset.
            if (zone.getRules().getValidOffsets(local).size() != 1) { return null; }
            return local.atZone(zone).toInstant();
        } catch (java.time.DateTimeException ex) { return null; }
    }
}
