package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.dto.FileManagerContent;
import com.windsoft.shipyard.dto.FileManagerEntry;
import com.windsoft.shipyard.service.FileManagerService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.RandomAccessFile;
import com.windsoft.shipyard.dto.LogTailSnapshot;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-16
 * @description 基于 Java NIO 的服务器文件管理实现
 */
@Service
@Slf4j
public class FileManagerServiceImpl implements FileManagerService {
    private static final String CROSS_DIRECTORY_CREATION_FORBIDDEN = "禁止跨目录创建";
    private static final String DRIVE_SEPARATOR = ":";
    private static final String WINDOWS_PATH_SEPARATOR = "\\";
    private static final String UNIX_PATH_SEPARATOR = "/";
    private static final String PARENT_NOT_DIRECTORY = "父路径不是目录";
    private static final String PARENT_DIRECTORY = "..";
    private static final String CURRENT_DIRECTORY = ".";

    private static final int LOG_TAIL_BYTES = 128 * 1024;
    private static final int LOG_TAIL_LINES = 100;
    private static final char LOG_NEWLINE = '\n';
    private static final int UTF8_CONTINUATION_MASK = 0xC0;
    private static final int UTF8_CONTINUATION_PREFIX = 0x80;

    /**
     * 从末尾最多读取 128 KiB 并保留最后 100 行；兼容轮转、清空、UTF-8 和 CRLF。
     * @param path 日志绝对路径
     * @return 有界日志末尾快照
     * @throws IllegalArgumentException 路径非法或文件不可读时抛出
     */
    @Override
    public LogTailSnapshot tail(String path) {
        if (path == null || path.trim().isEmpty() || !Paths.get(path).isAbsolute()) {
            throw new IllegalArgumentException("日志文件必须是服务器绝对路径");
        }
        Path file = resolveExisting(path);
        ensureRegularFile(file);
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            long size = input.length();
            long start = Math.max(0, size - LOG_TAIL_BYTES);
            input.seek(start);
            byte[] buffer = new byte[(int) (size - start)];
            int count = 0;
            int read;
            while (count < buffer.length && (read = input.read(buffer, count, buffer.length - count)) > 0) {
                count += read;
            }
            // A capped read may start inside a UTF-8 character or a partial line.
            int offset = 0;
            if (start > 0) {
                while (offset < count && buffer[offset] != LOG_NEWLINE) { offset++; }
                if (offset < count - 1) { offset++; }
                else { offset = 0; while (offset < count && (buffer[offset] & UTF8_CONTINUATION_MASK) == UTF8_CONTINUATION_PREFIX) { offset++; } }
            }
            String text = new String(buffer, offset, count - offset, StandardCharsets.UTF_8);
            int end = text.endsWith("\n") ? text.length() - 1 : text.length();
            int begin = end;
            int lines = 0;
            while (begin > 0) {
                begin--;
                if (text.charAt(begin) == LOG_NEWLINE && ++lines == LOG_TAIL_LINES) { begin++; break; }
            }
            return new LogTailSnapshot(file.getFileName().toString(), file.toString(), "FILE",
                    text.substring(begin), start > 0 || begin > 0, System.currentTimeMillis());
        } catch (IOException | SecurityException ex) {
            throw new IllegalArgumentException("日志读取失败，请检查路径、文件轮转和服务账号权限", ex);
        }
    }

    private static final long DEFAULT_TEXT_MAX_BYTES = 2 * 1024 * 1024L;

    @Value("${app.file-management.text-max-bytes:2097152}")
    private long textMaxBytes = DEFAULT_TEXT_MAX_BYTES;

    /**
     * 原子创建文件或目录，拒绝覆盖和目录穿越。
     * @param directory 已有父目录
     * @param name 单个条目名称
     * @param folder 是否为目录
     * @return 新建条目
     * @throws IllegalArgumentException 名称、权限无效或条目已存在
     */
    @Override
    public FileManagerEntry create(String directory, String name, boolean folder) {
        Path parent = resolveExisting(directory);
        if (!Files.isDirectory(parent)) { throw new IllegalArgumentException(PARENT_NOT_DIRECTORY); }
        if (name == null || name.trim().isEmpty() || name.contains(UNIX_PATH_SEPARATOR) || name.contains(WINDOWS_PATH_SEPARATOR) || name.contains(DRIVE_SEPARATOR)
                || ".".equals(name) || "..".equals(name) || !name.equals(name.trim())) {
            throw new IllegalArgumentException("名称必须是不含路径分隔符的单个文件名");
        }
        Path target = parent.resolve(name).normalize();
        if (!parent.equals(target.getParent())) { throw new IllegalArgumentException(CROSS_DIRECTORY_CREATION_FORBIDDEN); }
        try {
            if (folder) { Files.createDirectory(target); } else { Files.createFile(target); }
            return toEntry(target);
        } catch (IOException | SecurityException ex) { throw new IllegalArgumentException("创建失败，请检查权限和同名条目", ex); }
    }

    /**
     * 查询服务器根目录。
     *
     * @return 当前操作系统可用的根目录
     */
    @Override
    public List<FileManagerEntry> listRoots() {
        List<FileManagerEntry> roots = new ArrayList<>();
        Arrays.stream(File.listRoots()).map(File::toPath).forEach(root -> roots.add(toEntry(root)));
        return roots;
    }

    /**
     * 查询目录下的文件和子目录。
     *
     * @param path 目录绝对路径
     * @return 目录条目
     */
    @Override
    public List<FileManagerEntry> list(String path) {
        Path directory = resolveExisting(path);
        if (!Files.isDirectory(directory)) {
            throw new IllegalArgumentException("目标路径不是目录");
        }

        List<FileManagerEntry> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                entries.add(toEntry(entry));
            }
        } catch (IOException | SecurityException ex) {
            throw new IllegalArgumentException("目录不可读取，请检查服务账号权限", ex);
        }
        entries.sort(Comparator.comparing(FileManagerEntry::isDirectory).reversed()
                .thenComparing(FileManagerEntry::getName, String.CASE_INSENSITIVE_ORDER));
        return entries;
    }

    /**
     * 读取 UTF-8 文本文件。
     *
     * @param path 文件绝对路径
     * @return 文本文件内容
     */
    @Override
    public FileManagerContent readText(String path) {
        Path file = resolveExisting(path);
        ensureRegularFile(file);
        long size = fileSize(file);
        ensureTextSize(size);
        try {
            byte[] bytes = Files.readAllBytes(file);
            String content = decodeUtf8(bytes);
            return new FileManagerContent(file.getFileName().toString(), file.toString(), size, content);
        } catch (IOException ex) {
            throw new IllegalArgumentException("文件不可读取，请检查服务账号权限", ex);
        }
    }

    /**
     * 以原子替换方式保存 UTF-8 文本文件。
     *
     * @param path 文件绝对路径
     * @param content 文件内容
     */
    @Override
    public void writeText(String path, String content) {
        Path file = resolveExisting(path);
        ensureRegularFile(file);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        ensureTextSize(bytes.length);
        decodeUtf8(bytes);
        Path temporary = null;
        try {
            temporary = Files.createTempFile(file.getParent(), ".shipyard-edit-", ".tmp");
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicFailure) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            deleteTemporary(temporary);
            throw new IllegalArgumentException("文件保存失败，请检查服务账号权限", ex);
        }
    }

    /**
     * 上传文件到指定目录。
     *
     * @param directory 目标目录绝对路径
     * @param file 上传文件
     * @return 新文件条目
     */
    @Override
    public FileManagerEntry upload(String directory, MultipartFile file) {
        if (file == null) {
            throw new IllegalArgumentException("请选择要上传的文件");
        }
        Path targetDirectory = resolveExisting(directory);
        if (!Files.isDirectory(targetDirectory) || !Files.isWritable(targetDirectory)) {
            throw new IllegalArgumentException("上传目录不可写");
        }
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.trim().isEmpty()) {
            throw new IllegalArgumentException("无法识别上传文件名");
        }
        Path fileName = Paths.get(originalName).getFileName();
        if (fileName == null || fileName.toString().isEmpty()
                || ".".equals(fileName.toString()) || "..".equals(fileName.toString())) {
            throw new IllegalArgumentException("上传文件名无效");
        }
        Path target = targetDirectory.resolve(fileName.toString()).normalize();
        if (!target.getParent().equals(targetDirectory)) {
            throw new IllegalArgumentException("上传文件名不能包含目录");
        }
        try (InputStream input = file.getInputStream()) {
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
            return toEntry(target);
        } catch (IOException ex) {
            throw new IllegalArgumentException("文件上传失败，请检查目录权限", ex);
        }
    }

    /**
     * 创建指定文件资源。
     *
     * @param path 文件绝对路径
     * @return 文件资源
     */
    @Override
    public Resource download(String path) {
        Path file = resolveExisting(path);
        ensureRegularFile(file);
        return new FileSystemResource(file);
    }

    /**
     * 重命名文件或目录。
     *
     * @param path 原路径
     * @param newName 新文件名
     * @return 重命名后的条目
     */
    @Override
    public FileManagerEntry rename(String path, String newName) {
        Path source = resolveExisting(path);
        String normalizedName = newName == null ? "" : newName.trim();
        if (normalizedName.isEmpty() || CURRENT_DIRECTORY.equals(normalizedName) || PARENT_DIRECTORY.equals(normalizedName)
                || !Paths.get(normalizedName).getFileName().toString().equals(normalizedName)) {
            throw new IllegalArgumentException("新名称必须是单个文件名");
        }
        Path target = source.resolveSibling(normalizedName);
        if (Files.exists(target)) {
            throw new IllegalArgumentException("目标名称已存在");
        }
        try {
            Files.move(source, target);
            return toEntry(target);
        } catch (IOException ex) {
            throw new IllegalArgumentException("重命名失败，请检查目录权限", ex);
        }
    }

    /**
     * 删除文件或空目录。
     *
     * @param path 待删除路径
     */
    @Override
    public void delete(String path) {
        Path target = resolveExisting(path);
        if (target.getParent() == null) {
            throw new IllegalArgumentException("不能删除文件系统根目录");
        }
        if (Files.isDirectory(target)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(target)) {
                if (stream.iterator().hasNext()) {
                    throw new IllegalArgumentException("目录不为空，请先处理目录中的文件");
                }
            } catch (IOException | SecurityException ex) {
                throw new IllegalArgumentException("目录不可读取", ex);
            }
        }
        try {
            Files.delete(target);
        } catch (IOException ex) {
            throw new IllegalArgumentException("删除失败，请检查服务账号权限", ex);
        }
    }

    private Path resolveExisting(String path) {
        if (path == null || path.trim().isEmpty()) {
            Path[] roots = Arrays.stream(File.listRoots()).map(File::toPath).toArray(Path[]::new);
            if (roots.length == 0) {
                throw new IllegalArgumentException("无法识别服务器根目录");
            }
            return roots[0].toAbsolutePath().normalize();
        }
        Path resolved;
        try {
            resolved = Paths.get(path).toAbsolutePath().normalize();
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("路径格式无效", ex);
        }
        if (!Files.exists(resolved)) {
            throw new IllegalArgumentException("路径不存在");
        }
        return resolved;
    }

    private FileManagerEntry toEntry(Path path) {
        boolean directory = Files.isDirectory(path);
        long size = directory ? 0L : fileSize(path);
        long modifiedTime = 0L;
        try {
            FileTime time = Files.getLastModifiedTime(path);
            modifiedTime = time.toMillis();
        } catch (IOException | SecurityException ex) {
            log.debug("Cannot read last modified time for {}", path, ex);
        }
        return new FileManagerEntry(path.getFileName() == null ? path.toString() : path.getFileName().toString(),
                path.toAbsolutePath().normalize().toString(), directory, size, modifiedTime,
                Files.isReadable(path), Files.isWritable(path), !directory && isEditable(path, size));
    }

    private boolean isEditable(Path path, long size) {
        if (size > textMaxBytes || !Files.isReadable(path)) {
            return false;
        }
        try {
            decodeUtf8(Files.readAllBytes(path));
            return true;
        } catch (IOException | IllegalArgumentException ex) {
            return false;
        }
    }

    private void ensureRegularFile(Path path) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("目标路径不是普通文件");
        }
    }

    private long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException | SecurityException ex) {
            return 0L;
        }
    }

    private void ensureTextSize(long size) {
        if (size > textMaxBytes) {
            throw new IllegalArgumentException("文本文件超过可编辑大小限制：" + textMaxBytes + " 字节");
        }
    }

    private String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("仅支持 UTF-8 文本文件编辑", ex);
        }
    }

    private void deleteTemporary(Path temporary) {
        if (temporary == null) {
            return;
        }
        try {
            Files.deleteIfExists(temporary);
        } catch (IOException ex) {
            log.warn("Failed to delete temporary file {}", temporary, ex);
        }
    }
}
