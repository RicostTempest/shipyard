package com.windsoft.shipyard.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Pattern;

/** 旧版 uv 缓存的一次性清理清单。仅处理仓库内已识别的 cache，不跟随缓存中的链接。 */
final class LegacyUvCache {
    private static final Pattern BUCKET = Pattern.compile(
            "(archive|wheels|sdists|simple|flat-index|interpreter|builds|git|environments|prune|index|distributions)-v[0-9]+");
    private static final String SIGNATURE = "Signature: 8a477f597d28d172789f06886806bc55";
    private final Path root;
    private final Map<Path, BasicFileAttributes> entries = new LinkedHashMap<>();
    private int archives;
    private String blocked;

    // Only versioned uv buckets belong to this migration. Sibling directories can be independent caches.
    static boolean isBucket(Path path) {
        return BUCKET.matcher(path.getFileName().toString()).matches()
                && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    LegacyUvCache(PythonDependencyRepository.Lease lease) throws IOException {
        root = lease.resources.resolveSibling("cache");
        if (!root.equals(lease.cache)) throw new IOException("旧缓存路径无效");
        PythonDependencyRepository.noLinks(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("旧缓存目录不可用");
        checkMounts(root.toRealPath());
        Path marker = root.resolve("CACHEDIR.TAG");
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 4096
                || !new String(Files.readAllBytes(marker), StandardCharsets.US_ASCII).startsWith(SIGNATURE)) {
            blocked = "未找到有效的缓存目录标识";
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.equals(root)) {
                    if (dir.getParent().equals(root) && !isBucket(dir)) return FileVisitResult.SKIP_SUBTREE;
                    if (dir.getParent().getParent().equals(root) && dir.getParent().getFileName().toString().startsWith("archive-v"))
                        archives++;
                }
                record(dir, attrs);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (file.getParent().equals(root)) {
                    if (BUCKET.matcher(file.getFileName().toString()).matches()) blocked = "uv 缓存目录类型异常";
                    if (!file.getFileName().toString().equals("CACHEDIR.TAG")) return FileVisitResult.CONTINUE;
                }
                if (!attrs.isRegularFile() && !attrs.isSymbolicLink()) blocked = "包含特殊文件";
                record(file, attrs);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void record(Path path, BasicFileAttributes attrs) throws IOException {
        if (entries.size() >= 500000) throw new IOException("旧缓存文件过多，请人工核对");
        // Windows directory enumeration can omit file keys. Use the same lookup as deletion.
        entries.put(path, attrs.fileKey() == null
                ? Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS) : attrs);
    }

    // Reject nested mounts, including same-device bind mounts, before scanning or removing files.
    private static void checkMounts(Path root) throws IOException {
        if (!System.getProperty("os.name", "").startsWith("Linux")) return;
        for (String line : Files.readAllLines(Paths.get("/proc/self/mountinfo"), StandardCharsets.UTF_8)) {
            String mount = line.split(" ", 6)[4].replace("\\040", " ").replace("\\011", "\t")
                    .replace("\\012", "\n").replace("\\134", "\\");
            if (Paths.get(mount).startsWith(root)) throw new IOException("旧缓存中存在挂载点，禁止清理");
        }
    }

    private boolean unchanged(BasicFileAttributes a, BasicFileAttributes b) {
        return b != null && a.isDirectory() == b.isDirectory() && a.isSymbolicLink() == b.isSymbolicLink()
                && Objects.equals(a.fileKey(), b.fileKey()) && a.size() == b.size()
                && a.lastModifiedTime().equals(b.lastModifiedTime());
    }

    void clear(PythonDependencyRepository.Lease lease, int verified, Object scanned) throws IOException {
        if (entries.size() == 1 && blocked == null) return;
        if (blocked != null) throw new IOException(blocked);
        if (archives == 0 || verified != archives || !Integer.valueOf(archives).equals(scanned))
            throw new IOException("已校验的 Wheel 数量与旧缓存归档不一致");
        LegacyUvCache current = new LegacyUvCache(lease);
        if (current.blocked != null || !root.equals(current.root) || entries.size() != current.entries.size()
                || !entries.entrySet().stream().allMatch(e -> unchanged(e.getValue(), current.entries.get(e.getKey()))))
            throw new IOException("整理期间旧缓存发生变化，请重试");

        // Children precede parents. Never recursively remove an unlisted file or the repository root.
        List<Path> paths = new ArrayList<>(entries.keySet());
        Collections.reverse(paths);
        for (Path path : paths) {
            if (path.equals(root) || path.getParent().equals(root)) continue;
            deleteListed(path);
        }
        for (Path path : paths) {
            if (path.getParent().equals(root) && !path.getFileName().toString().equals("CACHEDIR.TAG")) deleteListed(path);
        }
        // Leave the root marker, lock and unrelated files intact for other cache users.
    }

    private void deleteListed(Path path) throws IOException {
        if (!path.startsWith(root) || path.equals(root) || !entries.containsKey(path))
            throw new IOException("清理路径超出旧缓存范围");
        PythonDependencyRepository.noLinks(path.getParent());
        BasicFileAttributes before = entries.get(path);
        BasicFileAttributes now = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (before.isDirectory() ? !now.isDirectory() || !Objects.equals(before.fileKey(), now.fileKey()) : !unchanged(before, now))
            throw new IOException("清理期间旧缓存发生变化，已停止");
        Files.delete(path);
    }
}
