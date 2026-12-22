package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证依赖仓库持久化、同名不可覆盖、归档边界和任务目录保护
 */
class PythonDependencyRepositoryTest {
    @TempDir Path temporary;
    PythonDependencyRepository repository;
    Path directory;
    @BeforeEach void setup() throws Exception {
        repository = new PythonDependencyRepository(temporary.resolve("settings.json").toString(), new ObjectMapper());
        directory = Files.createDirectory(temporary.resolve("repository"));
    }
    private void configure(boolean online) throws Exception {
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings(); settings.setDirectory(directory.toString()); settings.setAutoPull(online); repository.configure(settings);
    }
    static byte[] wheel(String packageName, String version, String payload) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("demo_pkg-1.0.dist-info/METADATA")); zip.write(("Metadata-Version: 2.1\nName: " + packageName + "\nVersion: " + version + "\n\n").getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
            zip.putNextEntry(new ZipEntry("demo_pkg/__init__.py")); zip.write(payload.getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
        } return bytes.toByteArray();
    }
    private MockMultipartFile upload(String name, byte[] content) { return new MockMultipartFile("file", name, "application/octet-stream", content); }
    @Test void migratesIndexesIntoRelationalCatalogAndImportsLooseFiles() throws Exception {
        configure(false);
        String name = "demo_pkg-1.0-py3-none-any.whl";
        String sha = repository.upload(upload(name, wheel("Demo.Pkg", "1.0", "one"))).getId();
        Path db = directory.resolve("wheelhouse.sqlite");
        assertTrue(Files.deleteIfExists(db));
        repository = new PythonDependencyRepository(temporary.resolve("settings.json").toString(), new ObjectMapper());
        assertEquals(sha, repository.packages().get(0).getId());
        Files.write(directory.resolve("packages/demo_pkg-2.0-cp311-cp311-linux_aarch64.whl"), wheel("demo_pkg", "2.0", "two"));
        Files.write(directory.resolve("packages/bad.whl"), new byte[]{1});
        Map<String, Object> scan = repository.rebuildCatalog();
        assertEquals(1, scan.get("added"));
        assertEquals(2, scan.get("files"));
        assertEquals(1, ((List<?>) scan.get("issues")).size());
        assertEquals(0, repository.rebuildCatalog().get("added"));
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + db);
             java.sql.Statement statement = c.createStatement();
             java.sql.ResultSet rows = statement.executeQuery("SELECT count(distinct p.name),count(distinct r.version),max(f.platform_tag) FROM wheel_package p JOIN wheel_release r USING(name) JOIN wheel_file f USING(name,version)")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1));
            assertEquals(2, rows.getInt(2));
            assertEquals("linux_aarch64", rows.getString(3));
        }
        Files.delete(directory.resolve("index/" + sha + ".json"));
        assertTrue(Files.exists(repository.download(sha)));
        repository.delete(sha);
        assertEquals(1, repository.packages().size());
        assertTrue(Files.exists(directory.resolve("packages/bad.whl")));
    }

    @Test void replaysInterruptedWritesAndKeepsVariantsPrivate() throws Exception {
        configure(false);
        String name = "demo-1.0-py3-none-any.whl";
        Path file = Files.write(temporary.resolve(name), wheel("demo", "1.0", "payload"));
        List<String> hashes = Collections.singletonList(String.join("", Collections.nCopies(64, "b")));
        String id = repository.ingestBuiltWheel(file, hashes).getId();
        Files.createFile(directory.resolve(".wheelhouse-pending"));
        Files.write(directory.resolve("index/" + hashes.get(0) + ".json"), "null".getBytes("UTF-8"));
        assertEquals(hashes, repository.packagesFor("demo").get(0).getSourceHashes());
        assertTrue(repository.packagesFor("other").isEmpty());
        assertNull(repository.findWheel(id, name));
        assertFalse(Files.exists(directory.resolve(".wheelhouse-pending")));
        assertEquals(1, ((List<?>)repository.rebuildCatalog().get("issues")).size());
        assertNull(repository.findWheel(id, name));
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            assertThrows(IllegalArgumentException.class, repository::rebuildCatalog);
        }
    }

    @Test void createsDefaultRepositoryAndRegistersDownloadableWheelWithSourceDigest() throws Exception {
        repository.ensureDefault();
        Path root = temporary.resolve("dependency-repository");
        assertEquals(root.toString(), repository.overview().get("directory"));
        assertTrue(Files.isDirectory(root.resolve("cache")));
        Path snapshot = Files.createDirectory(temporary.resolve("snapshot"));
        Path wheels = Files.createDirectory(snapshot.resolve("wheels"));
        byte[] content = wheel("demo-pkg", "1.0", "built");
        String name = "demo_pkg-1.0-py3-none-any.whl";
        Path selected = Files.write(wheels.resolve(name), content);
        String sha = ProjectResourceStorage.hash(selected);
        String sourceSha = new String(new char[64]).replace('\0', 'b');
        Files.write(snapshot.resolve("wheel-requirements.txt"), "demo-pkg==1.0\n".getBytes(StandardCharsets.UTF_8));
        ObjectMapper mapper = new ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode manifest = mapper.createObjectNode();
        manifest.put("archiveSha256", sha).put("imageId", "sha256:" + sha);
        manifest.putArray("files").addObject().put("fileName", name).put("sha256", sha)
                .put("origin", "BUILT").putArray("sourceHashes").add(sourceSha);
        mapper.writeValue(snapshot.resolve("managed-wheels.json").toFile(), manifest);
        assertTrue(repository.registerSnapshot(snapshot));
        assertTrue(repository.registerSnapshot(snapshot));
        assertEquals(1, repository.packages().size());
        assertArrayEquals(content, Files.readAllBytes(repository.download(sha)));
        assertEquals(Collections.singletonList(sourceSha), repository.packages().get(0).getSourceHashes());
        assertTrue(Files.isRegularFile(root.resolve("packages/.shipyard-cache").resolve(sha + ".json")));
        Files.write(selected, "tampered".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> repository.registerSnapshot(snapshot));
        assertArrayEquals(content, Files.readAllBytes(repository.download(sha)));
        configure(true);
        repository.ensureDefault();
        assertEquals(directory.toString(), repository.overview().get("directory"));
        assertEquals(true, repository.overview().get("autoPull"));
    }

    @Test void persistsSettingsAndInjectsPolicyWithoutPython() throws Exception {
        assertFalse(repository.configured()); configure(true);
        PythonDependencyRepository restored = new PythonDependencyRepository(temporary.resolve("settings.json").toString(), new ObjectMapper());
        Map<String, String> env = new HashMap<>(); env.put("PYTHON_ONLINE", "false"); restored.applyEnvironment(env);
        assertEquals("true", env.get("PYTHON_ONLINE")); assertEquals(directory.resolve("install-cache").toString(), env.get("UV_CACHE_DIR"));
        assertEquals(directory.resolve("packages").toString(), env.get("SHIPYARD_DEPENDENCY_RESOURCES"));
        assertEquals(true, restored.overview().get("available"));
    }
    @Test void wheelCollectionWorksWithoutOldCacheAndWaitsForEarlierCollector() throws Exception {
        configure(false);
        Files.delete(directory.resolve("cache"));
        Map<String, String> environment = new HashMap<>();
        repository.applyEnvironment(environment);
        assertEquals(directory.resolve("install-cache").toString(), environment.get("UV_CACHE_DIR"));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        try {
            Future<Boolean> next;
            try (PythonDependencyRepository.Lease first = repository.acquireForWheelCollection()) {
                assertEquals(directory.resolve("packages"), first.resources);
                next = worker.submit(() -> {
                    started.countDown();
                    try (PythonDependencyRepository.Lease second = repository.acquireForWheelCollection()) {
                        return second != null;
                    }
                });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> next.get(100, TimeUnit.MILLISECONDS));
            }
            assertTrue(next.get(5, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test void deduplicatesByHashAndRejectsSameFilenameWithDifferentContents() throws Exception {
        configure(false); byte[] content = wheel("demo-pkg", "1.0", "one");
        PythonDependencyRepository.PackageInfo first = repository.upload(upload("demo_pkg-1.0-py3-none-any.whl", content));
        assertEquals(first.getId(), repository.upload(upload("demo_pkg-1.0-py3-none-any.whl", content)).getId());
        assertEquals(1, repository.packages().size()); assertEquals("demo-pkg", first.getName()); assertEquals("py3 / none / any", first.getTags());
        assertThrows(IllegalArgumentException.class, () -> repository.upload(upload("demo_pkg-1.0-py3-none-any.whl", wheel("demo-pkg", "1.0", "two"))));
        assertArrayEquals(content, Files.readAllBytes(repository.download(first.getId())));
    }
    @Test void fullImportRestoresOnlyTheVerifiedVariantAndPreservesOtherBytes() throws Exception {
        configure(false);
        String name = "demo_pkg-1.0-py3-none-any.whl";
        byte[] prior = wheel("demo-pkg", "1.0", "prior");
        PythonDependencyRepository.PackageInfo first = repository.upload(upload(name, prior));
        Path full = Files.createDirectory(temporary.resolve("full"));
        byte[] original = wheel("demo-pkg", "1.0", "original");
        String sha = ProjectResourceStorage.hash(Files.write(full.resolve(name), original));
        repository.ingestForExport(full, Collections.emptySet());
        Path variant = repository.download(sha);
        Files.write(variant, new byte[]{1});
        assertThrows(IllegalArgumentException.class, () -> repository.download(sha));
        repository.ingestForExport(full, Collections.emptySet());
        assertArrayEquals(original, Files.readAllBytes(repository.download(sha)));
        repository.delete(sha);
        assertArrayEquals(prior, Files.readAllBytes(repository.download(first.getId())));
    }

    @Test void blocksPathTraversalMetadataMismatchAndMalformedArchive() throws Exception {
        configure(false);
        assertThrows(IllegalArgumentException.class, () -> repository.upload(upload("../outside.whl", new byte[]{1})));
        assertThrows(IllegalArgumentException.class, () -> repository.upload(upload("demo_pkg-1.1-py3-none-any.whl", wheel("demo-pkg", "1.0", "one"))));
        assertThrows(IllegalArgumentException.class, () -> repository.upload(upload("demo_pkg-1.0-py3-none-any.whl", new byte[]{1, 2, 3})));
        try (java.util.stream.Stream<Path> files = Files.list(directory.resolve("packages"))) { assertEquals(0, files.count()); }
    }
    @Test void rejectsArchiveMemberTraversal() throws Exception {
        configure(false); ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) { zip.putNextEntry(new ZipEntry("../escape")); zip.write(1); zip.closeEntry(); }
        assertThrows(IllegalArgumentException.class, () -> repository.upload(upload("demo_pkg-1.0-py3-none-any.whl", bytes.toByteArray())));
    }
    @Test void detectsTamperingOnDownloadAndDeletesOnlySelectedResource() throws Exception {
        configure(false);
        PythonDependencyRepository.PackageInfo item = repository.upload(upload("demo_pkg-1.0-py3-none-any.whl", wheel("demo-pkg", "1.0", "one")));
        Files.write(directory.resolve("packages").resolve(item.getFileName()), new byte[]{1});
        assertThrows(IllegalArgumentException.class, () -> repository.download(item.getId()));
        Files.write(directory.resolve("unrelated.txt"), "preserve".getBytes(StandardCharsets.UTF_8)); repository.delete(item.getId());
        assertTrue(repository.packages().isEmpty()); assertEquals("preserve", new String(Files.readAllBytes(directory.resolve("unrelated.txt")), StandardCharsets.UTF_8));
    }
    @Test void taskLeasePreventsDirectoryChangesAndDeletionUntilClosed() throws Exception {
        configure(false);
        PythonDependencyRepository.PackageInfo item = repository.upload(upload("demo_pkg-1.0-py3-none-any.whl", wheel("demo-pkg", "1.0", "one")));
        PythonDependencyRepository.Lease lease = repository.acquire(); assertNotNull(lease);
        assertThrows(IllegalArgumentException.class, () -> configure(true));
        assertThrows(IllegalArgumentException.class, () -> repository.delete(item.getId()));
        lease.close(); lease.close(); configure(true); repository.delete(item.getId()); assertEquals(0, repository.overview().get("activeTasks"));
    }
    @Test void ingestsCollectedPackagesAndPreservesOldRepositoryWhenSwitching() throws Exception {
        configure(true); Path collected = Files.createDirectory(temporary.resolve("collected"));
        Files.write(collected.resolve("demo_pkg-1.0-py3-none-any.whl"), wheel("demo-pkg", "1.0", "one")); assertTrue(repository.ingestForExport(collected, Collections.emptySet()).isEmpty());
        assertEquals("COLLECTED", repository.packages().get(0).getOrigin());
        Path previous = directory; directory = Files.createDirectory(temporary.resolve("new-repository")); configure(false);
        assertEquals(0, repository.packages().size());
        try (java.util.stream.Stream<Path> files = Files.list(previous.resolve("packages"))) { assertEquals(1, files.count()); }
    }
    @Test void createsMissingParentsOnSaveAndPreservesExistingContent() throws Exception {
        directory = temporary.resolve("nested/repo");
        configure(false);
        for (String name : Arrays.asList("packages", "index", "cache")) assertTrue(Files.isDirectory(directory.resolve(name)));
        Path existing = Files.createFile(directory.resolve("keep"));
        configure(true);
        assertTrue(Files.exists(existing));
    }
    @Test void rejectsRelativeRootAndFilePaths() throws Exception {
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings();
        settings.setDirectory("relative"); assertThrows(IllegalArgumentException.class, () -> repository.configure(settings));
        settings.setDirectory(temporary.getRoot().toString()); assertThrows(IllegalArgumentException.class, () -> repository.configure(settings));
        settings.setDirectory(Files.createFile(temporary.resolve("file")).toString()); assertThrows(IllegalArgumentException.class, () -> repository.configure(settings));
    }
}
