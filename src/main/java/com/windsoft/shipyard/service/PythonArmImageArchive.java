package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.io.input.BoundedInputStream;

/**
 * @author xiesong
 * @date 2026-11-25
 * @description 从 Docker save 归档中选取 ARM64 Python 镜像并隔离导入标签
 */
final class PythonArmImageArchive {
    private static final String MANIFEST = "manifest.json";
    private static final long MAX_BYTES = 4L * 1024 * 1024 * 1024;
    private static final int MAX_JSON_BYTES = 1024 * 1024;

    private PythonArmImageArchive() { }

    static void prepare(Path source, Path destination, String reference, String alias, ObjectMapper mapper) throws IOException {
        JsonNode manifest = readManifest(source, mapper);
        if (manifest == null || !manifest.isArray()) throw new IllegalArgumentException("请选择 Docker save 生成的镜像归档");
        ObjectNode selected = null;
        for (JsonNode item : manifest) {
            if (!item.isObject() || !item.path("RepoTags").isArray()) continue;
            for (JsonNode tag : item.path("RepoTags")) {
                if (reference.equals(tag.asText()) || alias.equals(tag.asText())) {
                    if (selected != null && selected != item) throw new IllegalArgumentException("归档中同名镜像有多个版本，请单独导出 ARM64 镜像");
                    selected = (ObjectNode) item;
                    break;
                }
            }
        }
        if (selected == null) throw new IllegalArgumentException("归档不包含所选 Python 基础镜像：" + reference);
        String config = blobPath(selected.path("Config"), "[a-f0-9]{64}\\.json");
        JsonNode layers = selected.path("Layers");
        if (!layers.isArray() || layers.size() > 256) throw new IllegalArgumentException("归档含无效的镜像层清单");
        ArrayNode normalizedLayers = mapper.createArrayNode();
        Set<String> pending = new LinkedHashSet<>();
        pending.add(config);
        for (JsonNode layer : layers) {
            String name = blobPath(layer, "[a-f0-9]{64}/layer\\.tar");
            if (name.equals(config)) throw new IllegalArgumentException("归档将镜像配置声明为镜像层");
            pending.add(name);
            normalizedLayers.add(name);
        }
        try (TarArchiveInputStream input = open(source);
             TarArchiveOutputStream output = new TarArchiveOutputStream(Files.newOutputStream(destination))) {
            output.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
            TarArchiveEntry entry;
            long remaining = MAX_BYTES;
            while (!pending.isEmpty() && (entry = input.getNextEntry()) != null) {
                remaining = subtract(remaining, entry);
                String name = cleanName(entry.getName());
                if (!pending.remove(name)) continue;
                validateFile(entry);
                if (config.equals(name)) {
                    byte[] data = readJsonBytes(input, entry);
                    JsonNode metadata = mapper.readTree(data);
                    JsonNode labels = metadata == null ? mapper.missingNode() : metadata.path("config").path("Labels");
                    if (metadata == null || !"linux".equals(metadata.path("os").asText())
                            || !"arm64".equals(metadata.path("architecture").asText())
                            || !"2".equals(labels.path("io.pywork.runtime").asText())
                            || !"0.13.7".equals(labels.path("io.pywork.uv.version").asText())) {
                        throw new IllegalArgumentException("需要 Linux ARM64 的 PYWORK runtime v2（UV 0.13.7）镜像");
                    }
                    write(output, name, data);
                } else {
                    TarArchiveEntry member = new TarArchiveEntry(name);
                    member.setSize(entry.getSize());
                    output.putArchiveEntry(member);
                    if (ProjectResourceStorage.copy(input, output, entry.getSize()) != entry.getSize()) {
                        throw new IOException("镜像层读取不完整");
                    }
                    output.closeArchiveEntry();
                }
            }
            if (!pending.isEmpty()) throw new IllegalArgumentException("归档缺少镜像配置或镜像层");
            ObjectNode archiveImage = mapper.createObjectNode();
            archiveImage.put("Config", config);
            archiveImage.set("Layers", normalizedLayers);
            archiveImage.putArray("RepoTags").add(alias);
            ArrayNode updatedManifest = mapper.createArrayNode().add(archiveImage);
            write(output, MANIFEST, mapper.writeValueAsBytes(updatedManifest));
        }
    }

    private static JsonNode readManifest(Path source, ObjectMapper mapper) throws IOException {
        try (TarArchiveInputStream input = open(source)) {
            TarArchiveEntry entry;
            long remaining = MAX_BYTES;
            while ((entry = input.getNextEntry()) != null) {
                remaining = subtract(remaining, entry);
                if (MANIFEST.equals(cleanName(entry.getName()))) {
                    validateFile(entry);
                    return mapper.readTree(readJsonBytes(input, entry));
                }
            }
        }
        return null;
    }

    private static TarArchiveInputStream open(Path source) throws IOException {
        BufferedInputStream raw = new BufferedInputStream(Files.newInputStream(source));
        try {
            raw.mark(2);
            boolean gzip = raw.read() == 0x1f && raw.read() == 0x8b;
            raw.reset();
            InputStream uncompressed = gzip ? new GZIPInputStream(raw) : raw;
            return new TarArchiveInputStream(new BoundedInputStream(uncompressed, MAX_BYTES + 16L * 1024 * 1024));
        } catch (IOException | RuntimeException error) {
            raw.close();
            throw error;
        }
    }

    private static long subtract(long remaining, TarArchiveEntry entry) {
        if (entry.getSize() < 0 || entry.getSize() > remaining) throw new IllegalArgumentException("镜像归档解压后超过 4 GB");
        return remaining - entry.getSize();
    }

    private static void validateFile(TarArchiveEntry entry) {
        if (!entry.isFile() || entry.isSparse()) throw new IllegalArgumentException("镜像归档包含无效的文件条目");
    }

    private static String blobPath(JsonNode node, String legacyPattern) {
        String name = cleanName(node.asText());
        if (!name.matches("blobs/sha256/[a-f0-9]{64}") && !name.matches(legacyPattern)) {
            throw new IllegalArgumentException("归档使用了不支持的镜像配置或镜像层路径");
        }
        return name;
    }

    private static String cleanName(String name) { return name.startsWith("./") ? name.substring(2) : name; }

    private static byte[] readJsonBytes(InputStream input, TarArchiveEntry entry) throws IOException {
        if (entry.getSize() <= 0 || entry.getSize() > MAX_JSON_BYTES) throw new IllegalArgumentException("镜像归档的元数据大小无效");
        byte[] bytes = new byte[(int) entry.getSize()];
        new DataInputStream(input).readFully(bytes);
        return bytes;
    }

    private static void write(TarArchiveOutputStream output, String name, byte[] bytes) throws IOException {
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(bytes.length);
        output.putArchiveEntry(entry);
        output.write(bytes);
        output.closeArchiveEntry();
    }
}
