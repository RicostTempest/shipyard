package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.service.PythonDependencyRepository.PackageInfo;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.springframework.stereotype.Service;

/** 以摘要区分同名 Wheel，离线交换时保留构建来源和平台标签。 */
@Service
public class WheelhouseTransfer {
    private final PythonDependencyRepository repository;
    private final ObjectMapper mapper;
    private static final long LIMIT = 1024L * 1024 * 1024;
    private static final String MANIFEST = "shipyard-wheels-v1.json";

    public WheelhouseTransfer(PythonDependencyRepository repository, ObjectMapper mapper) {
        this.repository = repository;
        this.mapper = mapper;
    }

    public void export(List<String> ids, OutputStream out) throws IOException {
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null) throw new IllegalArgumentException("请先配置仓库");
            Set<String> wanted = new HashSet<>(ids);
            Map<String, String> provenance = new HashMap<>();
            List<PackageInfo> items = new ArrayList<>();
            Map<String, Path> files = new LinkedHashMap<>();
            long total = 0;
            for (PackageInfo item : repository.packages()) {
                if (!wanted.remove(item.getId())) continue;
                if (!"WHEEL".equals(item.getType()) || (total += item.getSize()) > LIMIT)
                    throw new IllegalArgumentException("每次仅可导出合计不超过 1 GiB 的 Wheel");
                files.put(entry(item), repository.download(item.getId()));
                // v1 readers accept only UPLOAD/COLLECTED for direct files. Keep the original
                // provenance in the ZIP entry comment, never trusting it on import.
                if (!PythonDependencyRepository.derived(item) && !"UPLOAD".equals(item.getOrigin())) {
                    provenance.put(entry(item), item.getOrigin());
                    item.setOrigin("COLLECTED");
                }
                items.add(item);
            }
            if (!wanted.isEmpty() || items.isEmpty()) throw new IllegalArgumentException("请选择有效的 Wheel");
            byte[] manifest = mapper.writeValueAsBytes(items);
            if (manifest.length > 16 * 1024 * 1024) throw new IllegalArgumentException("清单过大，请分批导出");
            try (ZipOutputStream zip = new ZipOutputStream(out)) {
                zip.setLevel(0);
                zip.putNextEntry(new ZipEntry(MANIFEST));
                zip.write(manifest);
                for (Map.Entry<String, Path> file : files.entrySet()) {
                    ZipEntry entry = new ZipEntry(file.getKey());
                    entry.setComment(provenance.get(file.getKey()));
                    zip.putNextEntry(entry);
                    Files.copy(file.getValue(), zip);
                }
            }
        }
    }

    private static String entry(PackageInfo item) {
        return "wheels/" + item.getSha256() + "/" + item.getFileName();
    }

    public int restore(InputStream input) throws IOException {
        try (PythonDependencyRepository.Lease lease = repository.acquire();
             ZipInputStream zip = new ZipInputStream(input)) {
            if (lease == null) throw new IllegalArgumentException("请先配置仓库");
            ZipEntry first = zip.getNextEntry();
            if (first == null || !MANIFEST.equals(first.getName())) throw new IllegalArgumentException("请选择平台导出的 Wheel ZIP");
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            ProjectResourceStorage.copy(zip, data, 16 * 1024 * 1024);
            PackageInfo[] items = mapper.readValue(data.toByteArray(), PackageInfo[].class);
            if (items == null || items.length == 0 || items.length > 5000) throw new IllegalArgumentException("Wheel 数量无效");
            Path staging = Files.createTempDirectory(lease.resources.getParent(), ".wheel-import-");
            Map<Path, PackageInfo> files = new LinkedHashMap<>();
            try {
                long total = 0;
                Set<String> seen = new HashSet<>();
                for (PackageInfo item : items) {
                    ZipEntry next = zip.getNextEntry();
                    if (item == null || next == null || !entry(item).equals(next.getName())
                            || item.getSha256() == null || !item.getSha256().matches("[a-f0-9]{64}")
                            || !seen.add(item.getSha256()) || item.getSize() <= 0 || item.getSize() > PythonDependencyRepository.MAX_PACKAGE
                            || (total += item.getSize()) > LIMIT) throw new IllegalArgumentException("Wheel 清单、顺序或大小无效");
                    String name = item.getFileName();
                    ProjectResourceStorage.validateName(name);
                    List<String> hashes = item.getSourceHashes();
                    if (!name.endsWith(".whl") || hashes == null || hashes.size() > 100
                            || hashes.stream().anyMatch(h -> h == null || !h.matches("[a-f0-9]{64}"))
                            || (PythonDependencyRepository.derived(item) ? hashes.isEmpty()
                            : !hashes.isEmpty() || !PythonDependencyRepository.directOrigin(item.getOrigin())))
                        throw new IllegalArgumentException("Wheel 来源无效");
                    Path path = staging.resolve(item.getSha256()).resolve(name);
                    Files.createDirectory(path.getParent());
                    files.put(path, item);
                    try (OutputStream out = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)) {
                        ProjectResourceStorage.copy(zip, out, item.getSize());
                    }
                    if (Files.size(path) != item.getSize() || !item.getSha256().equals(ProjectResourceStorage.hash(path)))
                        throw new IllegalArgumentException("Wheel 摘要不匹配 " + name);
                    PythonPackageArchive.inspect(path, name);
                }
                if (zip.getNextEntry() != null) throw new IllegalArgumentException("ZIP 包含未登记文件");
                for (Map.Entry<Path, PackageInfo> file : files.entrySet()) {
                    PackageInfo item = file.getValue();
                    if ("CACHE_REBUILT".equals(item.getOrigin())) repository.ingestCache(file.getKey(), item.getSourceHashes());
                    else repository.ingestCompletedWheel(file.getKey(), item.getSha256(), item.getSourceHashes(), true);
                }
                return files.size();
            } finally {
                for (Path path : files.keySet()) {
                    Files.deleteIfExists(path);
                    Files.deleteIfExists(path.getParent());
                }
                Files.deleteIfExists(staging);
            }
        }
    }
}
