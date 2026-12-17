package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.dto.FileManagerContent;
import com.windsoft.shipyard.dto.FileManagerEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author xiesong
 * @date 2026-11-16
 * @description 服务器文件管理读写和路径操作测试
 */
class FileManagerServiceImplTest {

    @TempDir
    Path tempDirectory;

    private FileManagerServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new FileManagerServiceImpl();
        ReflectionTestUtils.setField(service, "textMaxBytes", 128L);
    }

    @Test
    void createIsAtomicAndRejectsTraversal() throws Exception {
        FileManagerEntry file=service.create(tempDirectory.toString(),"new.txt",false);
        assertTrue(Files.exists(java.nio.file.Paths.get(file.getPath())));
        assertThrows(IllegalArgumentException.class,()->service.create(tempDirectory.toString(),"new.txt",false));
        assertThrows(IllegalArgumentException.class,()->service.create(tempDirectory.toString(),"../outside",false));
        assertThrows(IllegalArgumentException.class,()->service.create(tempDirectory.toString(),"..\\outside",false));
        assertTrue(service.create(tempDirectory.toString(),"folder",true).isDirectory());
    }

    @Test
    void textFilesCanBeReadWrittenRenamedAndDeleted() throws Exception {
        Path file = tempDirectory.resolve("application.yml");
        Files.write(file, "server:\n  port: 8210\n".getBytes(StandardCharsets.UTF_8));

        FileManagerContent content = service.readText(file.toString());
        assertEquals("server:\n  port: 8210\n", content.getContent());
        service.writeText(file.toString(), "server:\n  port: 8220\n");
        assertEquals("server:\n  port: 8220\n", new String(Files.readAllBytes(file), StandardCharsets.UTF_8));

        FileManagerEntry renamed = service.rename(file.toString(), "application-prod.yml");
        assertEquals("application-prod.yml", renamed.getName());
        service.delete(renamed.getPath());
        assertTrue(Files.notExists(tempDirectory.resolve("application-prod.yml")));
    }

    @Test
    void uploadSupportsEmptyFilesAndDownloadReturnsResource() throws Exception {
        MockMultipartFile upload = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);
        FileManagerEntry entry = service.upload(tempDirectory.toString(), upload);

        assertEquals(0L, entry.getSize());
        Resource resource = service.download(entry.getPath());
        assertTrue(resource.exists());
    }

    @Test
    void binaryAndOversizedFilesCannotBeEdited() throws Exception {
        Path binary = tempDirectory.resolve("image.bin");
        Files.write(binary, new byte[] {(byte) 0xC3, (byte) 0x28});
        assertThrows(IllegalArgumentException.class, () -> service.readText(binary.toString()));

        Path oversized = tempDirectory.resolve("large.txt");
        Files.write(oversized, new byte[129]);
        assertThrows(IllegalArgumentException.class, () -> service.readText(oversized.toString()));
    }

    @Test
    void listReturnsDirectoriesBeforeFiles() throws Exception {
        Files.createDirectory(tempDirectory.resolve("z-dir"));
        Files.write(tempDirectory.resolve("a.txt"), new byte[] {1});

        List<FileManagerEntry> entries = service.list(tempDirectory.toString());

        assertEquals("z-dir", entries.get(0).getName());
        assertEquals("a.txt", entries.get(1).getName());
    }

    @Test
    void tailsLastHundredUtf8LinesWithoutEditorSizeLimit() throws Exception {
        Path log = tempDirectory.resolve("service.log");
        StringBuilder content = new StringBuilder();
        for (int line = 1; line <= 135; line++) { content.append("日志 ").append(line).append("\r\n"); }
        Files.write(log, content.toString().getBytes(StandardCharsets.UTF_8));
        com.windsoft.shipyard.dto.LogTailSnapshot tail = service.tail(log.toString());
        assertEquals("FILE", tail.getSource());
        assertTrue(tail.getContent().startsWith("日志 36\r\n"));
        assertTrue(tail.getContent().endsWith("日志 135\r\n"));
        assertEquals(100, tail.getContent().split("\n").length);
        assertTrue(tail.isTruncated());
    }

    @Test
    void tailFollowsAppendTruncateRotationAndEmptyFiles() throws Exception {
        Path log = tempDirectory.resolve("service.log"); Files.createFile(log);
        assertEquals("", service.tail(log.toString()).getContent());
        Files.write(log, "first\n".getBytes(StandardCharsets.UTF_8));
        Files.write(log, "second".getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        assertEquals("first\nsecond", service.tail(log.toString()).getContent());
        Files.write(log, "truncated".getBytes(StandardCharsets.UTF_8));
        assertEquals("truncated", service.tail(log.toString()).getContent());
        Files.move(log, tempDirectory.resolve("service.log.1"));
        Files.write(log, "rotated\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("rotated\n", service.tail(log.toString()).getContent());
    }

    @Test
    void tailBoundsVeryLargeLinesAndRejectsMissingOrNonFiles() throws Exception {
        Path log = tempDirectory.resolve("huge.log");
        byte[] huge = new byte[300000]; java.util.Arrays.fill(huge, (byte) 'a');
        Files.write(log, huge);
        assertEquals(128 * 1024, service.tail(log.toString()).getContent().length());
        assertTrue(service.tail(log.toString()).isTruncated());
        assertThrows(IllegalArgumentException.class, () -> service.tail(tempDirectory.toString()));
        assertThrows(IllegalArgumentException.class, () -> service.tail(tempDirectory.resolve("missing.log").toString()));
        assertThrows(IllegalArgumentException.class, () -> service.tail("relative.log"));
    }
}
