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
}
