package com.windsoft.shipyard.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 统一项目资源路径、安全文件名、受限复制及文件内容摘要
 */
@Component
public class ProjectResourceStorage {
    private final Path root;
    /**
     * 配置服务器资源根目录。
     * @param root 资源根目录，默认服务器工作目录
     */
    public ProjectResourceStorage(@Value("${app.resource-root:${user.dir}}") String root) {
        this.root = Paths.get(root).toAbsolutePath().normalize();
    }
    /**
     * 创建并验证项目资源目录，拒绝任意级符号链接。
     * @param kind db/lib 或 artifact
     * @param code 项目编码
     * @return 已验证目录
     * @throws IOException 文件系统失败
     */
    public Path directory(String kind, String code) throws IOException {
        if (!"db/lib".equals(kind) && !"artifact".equals(kind)) throw new IllegalArgumentException("资源类型无效");
        if (code == null || !code.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) throw new IllegalArgumentException("服务编码无效");
        Path dir = root.resolve(kind).resolve(code).normalize();
        checkLinks(dir); Files.createDirectories(dir); checkLinks(dir);
        if (!dir.toRealPath().equals(dir)) throw new IllegalArgumentException("资源目录不能通过链接访问");
        return dir;
    }
    /**
     * 定位项目资源文件，不接受目录、盘符、控制字符或路径穿越。
     * @param kind 资源类别
     * @param code 项目编码
     * @param name 单个安全文件名
     * @return 项目内文件路径
     * @throws IOException 无法访问资源目录
     */
    public Path file(String kind, String code, String name) throws IOException {
        validateName(name); Path path = directory(kind, code).resolve(name); checkLinks(path); return path;
    }
    /**
     * 校验可跨 Windows/Linux 交换的单个文件名。
     * @param name 原文件名
     * @throws IllegalArgumentException 文件名不安全
     */
    public static void validateName(String name) {
        if (name == null || name.trim().isEmpty() || name.length() > 180 || name.endsWith(".") || name.endsWith(" ")
                || name.matches(".*[\\\\/:*?\"<>|].*") || name.chars().anyMatch(Character::isISOControl)
                || ".".equals(name) || "..".equals(name)
                || name.toUpperCase(java.util.Locale.ROOT).matches("(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?"))
            throw new IllegalArgumentException("文件名不安全或过长");
    }
    /**
     * 流式复制并限制解压后实际字节数。
     * @param input 来源流
     * @param output 目标流
     * @param limit 最大实际字节数
     * @return 实际复制字节数
     * @throws IOException 读取失败或超过限制
     */
    public static long copy(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[8192]; long size = 0; int n;
        while ((n = input.read(buffer)) != -1) { size += n; if (size > limit) throw new IllegalArgumentException("文件解压后超过大小限制，请拆分版本包"); output.write(buffer, 0, n); }
        return size;
    }
    /**
     * 流式计算 SHA-256 十六进制摘要。
     * @param file 普通文件
     * @return 64位小写摘要
     * @throws IOException 文件不可读
     */
    public static String hash(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[8192]; int n;
            try (InputStream in = Files.newInputStream(file)) { while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n); }
            StringBuilder value = new StringBuilder(); for (byte b : digest.digest()) value.append(String.format("%02x", b & 255)); return value.toString();
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    /**
     * 创建隔离上传暂存目录，处理完成由调用方清理。
     * @return 本次导入专用目录
     * @throws IOException 无法创建或目录为链接
     */
    public Path staging() throws IOException {
        Path dir=root.resolve(".import-staging"); checkLinks(dir); Files.createDirectories(dir);
        return Files.createTempDirectory(dir,"import-");
    }
    private void checkLinks(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent())
            if (Files.isSymbolicLink(current)) throw new IllegalArgumentException("资源路径不得包含符号链接");
    }
}
