package com.windsoft.shipyard.service.frontend;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 前端 ZIP 条目安全校验与受控解压组件
 */
@Component
public class FrontendArchiveValidator {

    private static final String PATH_SEPARATOR = "/";
    private static final String WINDOWS_ABSOLUTE_PATH_PATTERN = "^[A-Za-z]:.*";
    private static final char NULL_CHARACTER = '\0';

    private static final int BUFFER_SIZE = 8192;

    private final int maxEntries;
    private final long maxExpandedBytes;
    private final long maxSingleFileBytes;
    private final double maxCompressionRatio;

    /**
     * 创建前端 ZIP 校验器。
     *
     * @param maxEntries ZIP 最大条目数
     * @param maxExpandedBytes ZIP 最大展开字节数
     * @param maxSingleFileBytes 单文件最大展开字节数
     * @param maxCompressionRatio 最大允许压缩比
     */
    public FrontendArchiveValidator(
            @Value("${app.frontend.archive.max-entries:20000}") int maxEntries,
            @Value("${app.frontend.archive.max-expanded-bytes:2147483648}") long maxExpandedBytes,
            @Value("${app.frontend.archive.max-single-file-bytes:524288000}") long maxSingleFileBytes,
            @Value("${app.frontend.archive.max-compression-ratio:100}") double maxCompressionRatio) {
        this.maxEntries = maxEntries;
        this.maxExpandedBytes = maxExpandedBytes;
        this.maxSingleFileBytes = maxSingleFileBytes;
        this.maxCompressionRatio = maxCompressionRatio;
    }

    /**
     * 校验 ZIP 全部条目并生成不可变清单。
     *
     * @param archive ZIP 文件路径
     * @param preservePaths 服务器保护文件相对路径
     * @return 已通过校验的 ZIP 清单
     * @throws FrontendDeploymentException ZIP 不合法或超过安全限制时抛出
     */
    public ArchiveManifest validate(Path archive, Collection<String> preservePaths) {
        Set<String> protectedKeys = normalizePreservePathKeys(preservePaths);
        List<ArchiveEntry> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> files = new HashSet<>();
        Set<String> directories = new HashSet<>();
        long totalExpandedBytes = 0L;
        int deployableFiles = 0;

        try (ZipFile zipFile = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> zipEntries = zipFile.entries();
            while (zipEntries.hasMoreElements()) {
                ZipEntry zipEntry = zipEntries.nextElement();
                if (entries.size() >= maxEntries) {
                    throw new FrontendDeploymentException("前端发布包文件数量超过平台限制");
                }

                String normalizedName = normalizeArchiveEntryName(zipEntry.getName(), zipEntry.isDirectory());
                String key = normalizedKey(normalizedName);
                if (!seen.add(key)) {
                    throw new FrontendDeploymentException("前端发布包包含重复路径", normalizedName);
                }
                validatePathConflicts(normalizedName, zipEntry.isDirectory(), files, directories);

                long size = zipEntry.getSize();
                long compressedSize = zipEntry.getCompressedSize();
                if (!zipEntry.isDirectory()) {
                    if (size > maxSingleFileBytes) {
                        throw new FrontendDeploymentException("前端发布包包含超大文件", normalizedName);
                    }
                    if (size >= 0) {
                        totalExpandedBytes = Math.addExact(totalExpandedBytes, size);
                        if (totalExpandedBytes > maxExpandedBytes) {
                            throw new FrontendDeploymentException("前端发布包展开后大小超过平台限制");
                        }
                    }
                    if (size > 0 && compressedSize == 0) {
                        throw new FrontendDeploymentException("前端发布包包含异常压缩条目", normalizedName);
                    }
                    if (size > 0 && compressedSize > 0 && ((double) size / compressedSize) > maxCompressionRatio) {
                        throw new FrontendDeploymentException("前端发布包压缩比超过平台限制", normalizedName);
                    }
                }

                boolean protectedEntry = !zipEntry.isDirectory() && protectedKeys.contains(key);
                if (!zipEntry.isDirectory() && !protectedEntry) {
                    deployableFiles++;
                }
                entries.add(new ArchiveEntry(zipEntry.getName(), normalizedName, zipEntry.isDirectory(), protectedEntry));
            }
        } catch (FrontendDeploymentException ex) {
            throw ex;
        } catch (ZipException ex) {
            throw new FrontendDeploymentException("前端发布包不是有效的 ZIP 文件", ex.getMessage(), ex);
        } catch (ArithmeticException ex) {
            throw new FrontendDeploymentException("前端发布包展开后大小超过平台限制", ex.getMessage(), ex);
        } catch (IOException ex) {
            throw new FrontendDeploymentException("无法读取前端发布包", ex.getMessage(), ex);
        }

        if (entries.isEmpty()) {
            throw new FrontendDeploymentException("前端发布包为空，请重新上传有效的 ZIP 文件");
        }
        if (deployableFiles == 0) {
            throw new FrontendDeploymentException("前端发布包中没有可部署文件");
        }
        return new ArchiveManifest(entries, protectedKeys);
    }

    /**
     * 按已校验清单解压普通文件并跳过服务器保护文件。
     *
     * @param archive ZIP 文件路径
     * @param stagingDirectory 预发布目录
     * @param manifest 已校验 ZIP 清单
     * @param outputListener 部署日志监听器
     * @throws FrontendDeploymentException 解压失败或实际内容超过限制时抛出
     */
    public void extract(Path archive,
                        Path stagingDirectory,
                        ArchiveManifest manifest,
                        Consumer<String> outputListener) {
        Map<String, ArchiveEntry> manifestEntries = manifest.byOriginalName();
        long totalCopied = 0L;

        try (ZipFile zipFile = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> zipEntries = zipFile.entries();
            while (zipEntries.hasMoreElements()) {
                ZipEntry zipEntry = zipEntries.nextElement();
                ArchiveEntry entry = manifestEntries.get(zipEntry.getName());
                if (entry == null) {
                    throw new FrontendDeploymentException("前端发布包内容在校验后发生变化");
                }
                if (entry.isProtectedEntry()) {
                    publish(outputListener, "已过滤 ZIP 内服务器保护文件: " + entry.getNormalizedName());
                    continue;
                }

                Path target = stagingDirectory.resolve(entry.getNormalizedName()).normalize();
                if (!target.startsWith(stagingDirectory)) {
                    throw new FrontendDeploymentException("压缩包内容非法，包含越界路径", entry.getNormalizedName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }

                Path parent = target.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (InputStream input = zipFile.getInputStream(zipEntry);
                     OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                    long fileCopied = copyBounded(input, output, maxSingleFileBytes);
                    totalCopied = Math.addExact(totalCopied, fileCopied);
                    if (totalCopied > maxExpandedBytes) {
                        throw new FrontendDeploymentException("前端发布包展开后大小超过平台限制");
                    }
                }
            }
        } catch (FrontendDeploymentException ex) {
            throw ex;
        } catch (ArithmeticException ex) {
            throw new FrontendDeploymentException("前端发布包展开后大小超过平台限制", ex.getMessage(), ex);
        } catch (IOException ex) {
            throw new FrontendDeploymentException("前端发布包解压失败", ex.getMessage(), ex);
        }
    }

    /**
     * 规范化服务器保护文件路径。
     *
     * @param preservePaths 原始保护文件路径
     * @return 去重且保持配置顺序的规范化路径
     * @throws IllegalArgumentException 路径为空、为绝对路径或发生越界时抛出
     */
    public List<String> normalizePreservePaths(Collection<String> preservePaths) {
        if (preservePaths == null || preservePaths.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, String> unique = new LinkedHashMap<>();
        for (String preservePath : preservePaths) {
            String normalized = normalizeConfiguredPath(preservePath);
            unique.putIfAbsent(normalizedKey(normalized), normalized);
        }
        return new ArrayList<>(new LinkedHashSet<>(unique.values()));
    }

    private Set<String> normalizePreservePathKeys(Collection<String> preservePaths) {
        Set<String> keys = new HashSet<>();
        for (String path : normalizePreservePaths(preservePaths)) {
            keys.add(normalizedKey(path));
        }
        return keys;
    }

    private String normalizeConfiguredPath(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("前端保护文件路径不能为空");
        }
        return normalizeRelativePath(value.trim().replace('\\', '/'), false, "前端保护文件路径不合法");
    }

    private String normalizeArchiveEntryName(String value, boolean directory) {
        if (value == null || value.trim().isEmpty()) {
            throw new FrontendDeploymentException("前端发布包包含空路径条目");
        }
        String normalized = value.replace('\\', '/');
        while (directory && normalized.endsWith(PATH_SEPARATOR)) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        try {
            return normalizeRelativePath(normalized, directory, "前端发布包包含非法路径");
        } catch (IllegalArgumentException ex) {
            throw new FrontendDeploymentException(ex.getMessage(), value, ex);
        }
    }

    private String normalizeRelativePath(String value, boolean directory, String errorMessage) {
        if (value.indexOf(NULL_CHARACTER) >= 0 || value.startsWith(PATH_SEPARATOR) || value.matches(WINDOWS_ABSOLUTE_PATH_PATTERN)) {
            throw new IllegalArgumentException(errorMessage + "：" + value);
        }
        String[] segments = value.split(PATH_SEPARATOR, -1);
        List<String> clean = new ArrayList<>();
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.isEmpty() && directory && i == segments.length - 1) {
                continue;
            }
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException(errorMessage + "：" + value);
            }
            clean.add(segment);
        }
        if (clean.isEmpty()) {
            throw new IllegalArgumentException(errorMessage + "：" + value);
        }
        return String.join(PATH_SEPARATOR, clean);
    }

    private void validatePathConflicts(String name,
                                       boolean directory,
                                       Set<String> files,
                                       Set<String> directories) {
        String key = normalizedKey(name);
        String[] segments = name.split(PATH_SEPARATOR);
        StringBuilder parent = new StringBuilder();
        for (int i = 0; i < segments.length - 1; i++) {
            if (parent.length() > 0) {
                parent.append('/');
            }
            parent.append(segments[i]);
            String parentKey = normalizedKey(parent.toString());
            if (files.contains(parentKey)) {
                throw new FrontendDeploymentException("前端发布包中文件与目录路径冲突", name);
            }
            directories.add(parentKey);
        }
        if (directory) {
            if (files.contains(key)) {
                throw new FrontendDeploymentException("前端发布包中文件与目录路径冲突", name);
            }
            directories.add(key);
        } else {
            if (directories.contains(key)) {
                throw new FrontendDeploymentException("前端发布包中文件与目录路径冲突", name);
            }
            files.add(key);
        }
    }

    private long copyBounded(InputStream input, OutputStream output, long maxBytes) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long copied = 0L;
        int read;
        while ((read = input.read(buffer)) != -1) {
            copied += read;
            if (copied > maxBytes) {
                throw new FrontendDeploymentException("前端发布包包含超大文件");
            }
            output.write(buffer, 0, read);
        }
        return copied;
    }

    private String normalizedKey(String path) {
        return path.toLowerCase(Locale.ROOT);
    }

    private void publish(Consumer<String> outputListener, String message) {
        if (outputListener != null) {
            outputListener.accept(message);
        }
    }

    static class ArchiveManifest {
        private final List<ArchiveEntry> entries;
        private final Set<String> protectedKeys;

        ArchiveManifest(List<ArchiveEntry> entries, Set<String> protectedKeys) {
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.protectedKeys = Collections.unmodifiableSet(new HashSet<>(protectedKeys));
        }

        List<ArchiveEntry> getEntries() {
            return entries;
        }

        Set<String> getProtectedKeys() {
            return protectedKeys;
        }

        Map<String, ArchiveEntry> byOriginalName() {
            Map<String, ArchiveEntry> result = new HashMap<>(entries.size());
            for (ArchiveEntry entry : entries) {
                result.put(entry.getOriginalName(), entry);
            }
            return result;
        }
    }

    static class ArchiveEntry {
        private final String originalName;
        private final String normalizedName;
        private final boolean directory;
        private final boolean protectedEntry;

        ArchiveEntry(String originalName, String normalizedName, boolean directory, boolean protectedEntry) {
            this.originalName = originalName;
            this.normalizedName = normalizedName;
            this.directory = directory;
            this.protectedEntry = protectedEntry;
        }

        String getOriginalName() {
            return originalName;
        }

        String getNormalizedName() {
            return normalizedName;
        }

        boolean isDirectory() {
            return directory;
        }

        boolean isProtectedEntry() {
            return protectedEntry;
        }
    }
}
