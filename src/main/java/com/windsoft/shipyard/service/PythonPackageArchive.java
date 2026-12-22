package com.windsoft.shipyard.service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 不解压执行包代码的 Python wheel 与源码归档元数据校验
 */
final class PythonPackageArchive {
    private static final long MAX_EXPANDED = 2L * 1024 * 1024 * 1024;
    private static final int MAX_METADATA = 1024 * 1024;

    private PythonPackageArchive() { }

    static Map<String, String> inspect(Path file, String name) throws IOException {
        ProjectResourceStorage.validateName(name);
        String[] parts;
        Map<String, String> info;
        if (name.endsWith(".whl")) {
            parts = name.substring(0, name.length() - 4).split("-");
            if (parts.length < 5 || parts.length > 6) throw invalid();
            info = zipMetadata(file, true);
            info.put("type", "WHEEL");
            info.put("tags", String.join(" / ", Arrays.copyOfRange(parts, parts.length - 3, parts.length)));
        } else if (name.endsWith(".tar.gz") || name.endsWith(".zip")) {
            String stem = name.substring(0, name.length() - (name.endsWith(".zip") ? 4 : 7));
            int delimiter = stem.lastIndexOf('-');
            if (delimiter < 1) throw invalid();
            parts = new String[]{stem.substring(0, delimiter), stem.substring(delimiter + 1)};
            info = name.endsWith(".zip") ? zipMetadata(file, false) : tarMetadata(file);
            info.put("type", "SDIST");
            info.put("tags", "源码包 · 在运行镜像内构建");
        } else throw new IllegalArgumentException("支持上传 .whl、.tar.gz 或 .zip 格式的 Python 依赖包");
        if (!normalize(parts[0]).equals(normalize(info.get("name"))) || !parts[1].equals(info.get("version")))
            throw new IllegalArgumentException("包文件名与 METADATA / PKG-INFO 的名称或版本不一致");
        return info;
    }

    private static Map<String, String> zipMetadata(Path file, boolean wheel) throws IOException {
        Map<String, String> found = null;
        long total = 0; int count = 0;
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                safeEntry(entry.getName());
                if (++count > 20000 || entry.getSize() < 0 || (total += entry.getSize()) > MAX_EXPANDED) throw invalid();
                boolean metadata = wheel ? entry.getName().matches("[^/]+\\.dist-info/METADATA")
                    : entry.getName().matches("[^/]+/PKG-INFO");
                if (metadata) {
                    if (found != null || entry.getSize() > MAX_METADATA) throw invalid();
                    try (InputStream in = zip.getInputStream(entry)) { found = metadata(in); }
                }
            }
        }
        if (found == null) throw new IllegalArgumentException("依赖包缺少唯一的 METADATA / PKG-INFO");
        return found;
    }

    private static Map<String, String> tarMetadata(Path file) throws IOException {
        Map<String, String> found = null;
        long total = 0; int count = 0;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
            byte[] header = new byte[512];
            while (readBlock(in, header)) {
                boolean end = true; for (byte b : header) if (b != 0) { end = false; break; }
                if (end) break;
                long checksum = octal(header, 148, 8), actual = 0;
                for (int i = 0; i < header.length; i++) actual += i >= 148 && i < 156 ? 32 : header[i] & 255;
                if (checksum != actual) throw invalid();
                String name = text(header, 0, 100), prefix = text(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                safeEntry(name);
                long size = octal(header, 124, 12);
                if (++count > 20000 || size > MAX_EXPANDED || (total += size) > MAX_EXPANDED) throw invalid();
                byte kind = header[156];
                if (kind != 0 && kind != '0' && kind != '5' && kind != 'x' && kind != 'g')
                    throw new IllegalArgumentException("源码包不得包含链接或特殊设备文件");
                if (name.matches("[^/]+/PKG-INFO") && (kind == 0 || kind == '0')) {
                    if (found != null || size > MAX_METADATA) throw invalid();
                    byte[] data = new byte[(int)size]; readFully(in, data);
                    found = metadata(new ByteArrayInputStream(data));
                } else skip(in, size);
                skip(in, (512 - size % 512) % 512);
            }
        }
        if (found == null) throw new IllegalArgumentException("源码包缺少唯一的 PKG-INFO");
        return found;
    }

    private static Map<String, String> metadata(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ProjectResourceStorage.copy(in, out, MAX_METADATA);
        String name = null, version = null, requiresPython = null;
        for (String line : new String(out.toByteArray(), StandardCharsets.UTF_8).split("\\r?\\n")) {
            if (line.isEmpty()) break;
            if (line.startsWith("Name: ")) name = line.substring(6).trim();
            if (line.startsWith("Version: ")) version = line.substring(9).trim();
            if (line.startsWith("Requires-Python: ")) requiresPython = line.substring(17).trim();
        }
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,150}") || version == null
                || !version.matches("[A-Za-z0-9][A-Za-z0-9.!+_-]{0,100}")) throw invalid();
        Map<String, String> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("version", version);
        if (requiresPython != null && requiresPython.length() <= 1024) result.put("requiresPython", requiresPython);
        return result;
    }

    private static void safeEntry(String name) {
        if (name.isEmpty() || name.startsWith("/") || name.contains("\\") || name.contains(":")
                || Arrays.asList(name.split("/")).contains("..") || name.chars().anyMatch(Character::isISOControl)) throw invalid();
    }
    static String normalize(String value) { return value.toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-"); }
    private static String text(byte[] data, int start, int length) { int end = start; while (end < start + length && data[end] != 0) end++; return new String(data, start, end - start, StandardCharsets.UTF_8); }
    private static long octal(byte[] data, int start, int length) { String value = text(data, start, length).trim(); if (!value.matches("[0-7]+")) throw invalid(); try { return Long.parseLong(value, 8); } catch (NumberFormatException e) { throw invalid(); } }
    private static boolean readBlock(InputStream in, byte[] bytes) throws IOException { int first = in.read(); if (first < 0) return false; bytes[0] = (byte)first; int offset = 1; while (offset < bytes.length) { int n = in.read(bytes, offset, bytes.length - offset); if (n < 0) throw invalid(); offset += n; } return true; }
    private static void readFully(InputStream in, byte[] bytes) throws IOException { int offset = 0; while (offset < bytes.length) { int n = in.read(bytes, offset, bytes.length - offset); if (n < 0) throw invalid(); offset += n; } }
    private static void skip(InputStream in, long count) throws IOException { byte[] buffer = new byte[8192]; while (count > 0) { int n = in.read(buffer, 0, (int)Math.min(count, buffer.length)); if (n < 0) throw invalid(); count -= n; } }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Python 依赖包格式无效、元数据错误或超过展开限制"); }
}
