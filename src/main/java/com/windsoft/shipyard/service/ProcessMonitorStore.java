package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProcessMonitorRecord;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 在中心持久化目录中按监控记录保存原子快照
 */
@Slf4j
@RequiredArgsConstructor
final class ProcessMonitorStore {
    private final Path directory;
    private final ObjectMapper mapper;

    Map<String, ProcessMonitorRecord> load() throws IOException {
        Map<String, ProcessMonitorRecord> records = new LinkedHashMap<>();
        if (directory == null || Files.notExists(directory)) {
            return records;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.json")) {
            for (Path file : files) {
                try {
                    ProcessMonitorRecord record = mapper.readValue(file.toFile(), ProcessMonitorRecord.class);
                    String id = record.getSummary().getId();
                    if (!file.getFileName().toString().equals(id + ".json")
                            || record.getSummary().getStatus() == null
                            || record.getSamples() == null || record.getEvents() == null) {
                        throw new IOException("监控记录格式无效");
                    }
                    records.put(id, record);
                } catch (IOException | RuntimeException ex) {
                    log.warn("无法读取进程监控记录 {}", file, ex);
                }
            }
        }
        return records;
    }

    void save(ProcessMonitorRecord record) throws IOException {
        if (directory == null) {
            return;
        }
        Files.createDirectories(directory);
        String id = record.getSummary().getId();
        Path temporary = directory.resolve(id + ".tmp");
        try {
            mapper.writeValue(temporary.toFile(), record);
            Files.move(temporary, path(id), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    void delete(String id) throws IOException {
        if (directory != null) {
            Files.deleteIfExists(path(id));
        }
    }

    private Path path(String id) {
        return directory.resolve(id + ".json");
    }
}
