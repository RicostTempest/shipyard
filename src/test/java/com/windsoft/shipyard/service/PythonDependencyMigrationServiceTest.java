package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证缓存后台迁移的断网与只读约束、来源入库、重复迁移及失败释放
 */
class PythonDependencyMigrationServiceTest {
    @TempDir Path temporary;
    final ObjectMapper mapper = new ObjectMapper();
    PythonDependencyRepository repository;
    RuntimeCommandRunner runner;
    PythonDependencyMigrationService service;
    @BeforeEach void setup() throws Exception {
        repository = new PythonDependencyRepository(temporary.resolve("settings.json").toString(), mapper);
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings();
        settings.setDirectory(Files.createDirectory(temporary.resolve("repository")).toString()); repository.configure(settings);
        runner = mock(RuntimeCommandRunner.class);
        when(runner.run(argThat(command -> command != null && command.contains("info")), isNull(), eq(15)))
                .thenReturn(new RuntimeCommandRunner.Result(0, "linux/x86_64"));
        when(runner.run(anyList(), isNull(), eq(30))).thenReturn(new RuntimeCommandRunner.Result(0, "sha256:" + String.join("", Collections.nCopies(64, "a")) + " linux amd64"));
        service = new PythonDependencyMigrationService(repository, new ProjectResourceStorage(temporary.toString()), runner, mapper);
    }
    @AfterEach void close() { service.close(); }
    @Test void startupPersistsIssuesAndVerifiedFullImportRepairsOnlyExactWheel() throws Exception {
        Path root = temporary.resolve("repository");
        seedCache();
        String name = "demo-1.0-py3-none-any.whl";
        Path full = Files.createDirectory(temporary.resolve("full"));
        Path wheel = Files.write(full.resolve(name), PythonDependencyRepositoryTest.wheel("demo", "1.0", "original"));
        String sha = ProjectResourceStorage.hash(wheel);
        when(runner.run(anyList(), isNull(), eq(1800))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            String mount = command.stream().filter(value -> value.endsWith("dst=/work")).findFirst().get();
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            String data = "{\"entries\":[],\"errors\":[{\"fileName\":\"" + name + "\",\"sourceHashes\":[\"" + sha + "\"]}]}";
            Files.write(work.resolve("migration-result.json"), data.getBytes("UTF-8"));
            return new RuntimeCommandRunner.Result(0, "");
        });
        service.upgrade();
        assertEquals("PARTIAL", await().get("state"));
        waitIdle();
        assertTrue(Files.exists(root.resolve("maintenance/wheelhouse-v2.json")));
        service.close();
        service = new PythonDependencyMigrationService(repository, new ProjectResourceStorage(temporary.toString()), runner, mapper);
        service.upgrade();
        assertEquals("PARTIAL", service.list().get(0).get("state"));
        repository.ingestForExport(full, Collections.emptySet());
        assertEquals("SUCCESS", service.list().get(0).get("state"));
        verify(runner, times(1)).run(anyList(), isNull(), eq(1800));
    }

    private Path seedCache() throws Exception {
        Path cache = temporary.resolve("repository/cache");
        Files.write(cache.resolve("CACHEDIR.TAG"), "Signature: 8a477f597d28d172789f06886806bc55".getBytes("UTF-8"));
        return Files.write(Files.createDirectories(cache.resolve("archive-v0/demo")).resolve("payload"), new byte[]{1});
    }

    @Test void refusesIncompleteOrChangedCacheAndSkipsForeignFiles() throws Exception {
        Path payload = seedCache();
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            LegacyUvCache legacy = new LegacyUvCache(lease);
            assertThrows(java.io.IOException.class, () -> legacy.clear(lease, 0, 1));
            Files.write(payload, new byte[]{2,3});
            assertThrows(java.io.IOException.class, () -> legacy.clear(lease, 1, 1));
            Path foreign = Files.write(lease.cache.resolve("custom"), new byte[]{4});
            Path nested = Files.write(Files.createDirectories(lease.cache.resolve("cache/archive-v0/example")).resolve("data"), new byte[]{5});
            new LegacyUvCache(lease).clear(lease, 1, 1);
            assertTrue(Files.exists(foreign));
            assertTrue(Files.exists(nested));
            assertFalse(Files.exists(payload));
        }
    }

    @Test void migratesWithReadonlyCacheAndPersistsProvenanceIdempotently() throws Exception {
        // Reuse identical ZIP bytes across migration attempts, including the entry timestamps.
        byte[] rebuilt = PythonDependencyRepositoryTest.wheel("demo", "1.0", "payload");
        when(runner.run(anyList(), isNull(), eq(1800))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            assertTrue(command.contains("none")); assertTrue(command.contains("never"));
            assertTrue(command.stream().anyMatch(value -> value.endsWith("dst=/uv-cache,readonly")));
            String mount = command.stream().filter(value -> value.endsWith("dst=/work")).findFirst().get();
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            Files.createDirectory(work.resolve("wheels"));
            Path wheel = work.resolve("wheels/demo-1.0-py3-none-any.whl");
            Files.write(wheel, rebuilt);
            Map<String, Object> entry = new LinkedHashMap<>(); entry.put("fileName", wheel.getFileName().toString()); entry.put("sha256", ProjectResourceStorage.hash(wheel)); entry.put("sourceHashes", Collections.singletonList(String.join("", Collections.nCopies(64, "b"))));
            Map<String, Object> report = new LinkedHashMap<>(); report.put("entries", Collections.singletonList(entry)); report.put("scanned", 1); report.put("unreferenced", 0); report.put("errors", Collections.emptyList());
            mapper.writeValue(work.resolve("migration-result.json").toFile(), report);
            return new RuntimeCommandRunner.Result(0, "complete");
        });
        Path payload = seedCache();
        Path pip = Files.write(Files.createDirectories(temporary.resolve("repository/cache/pip/http-v2")).resolve("payload"), new byte[]{8});
        Path active = Files.write(Files.createDirectories(temporary.resolve("repository/install-cache/linux-arm64/runtime")).resolve("active"), new byte[]{1});
        service.start("runtime:test"); Map<String, Object> first = await(); assertEquals("SUCCESS", first.get("state"), first.toString());
        assertEquals(1, ((Map<?, ?>)first.get("result")).get("imported"));
        PythonDependencyRepository.PackageInfo info = repository.packages().get(0); assertEquals("CACHE_REBUILT", info.getOrigin());
        assertEquals(1, info.getSourceHashes().size());
        Path mapping = temporary.resolve("repository/packages/.shipyard-cache").resolve(info.getId() + ".json"); assertTrue(Files.isRegularFile(mapping));
        waitIdle();
        assertFalse(Files.exists(payload));
        assertTrue(Files.exists(active));
        assertArrayEquals(new byte[]{8}, Files.readAllBytes(pip));
        assertEquals(0L, repository.overview().get("legacyCacheBytes"));
        seedCache();
        service.upgrade(); Map<String, Object> second = await(); assertEquals(1, ((Map<?, ?>)second.get("result")).get("duplicate")); assertEquals(1, repository.packages().size());
        waitIdle();
        assertFalse(Files.exists(payload));
        service.upgrade();
        verify(runner, times(2)).run(anyList(), isNull(), eq(1800));
        repository.delete(info.getId()); assertFalse(Files.exists(mapping));
    }
    @Test void rejectsOverlappingMigrationAndReleasesLeaseOnFailure() throws Exception {
        CountDownLatch started = new CountDownLatch(1), finish = new CountDownLatch(1);
        when(runner.run(anyList(), isNull(), eq(1800))).thenAnswer(call -> { started.countDown(); finish.await(2, TimeUnit.SECONDS); return new RuntimeCommandRunner.Result(1, "invalid cache"); });
        service.start("runtime:test"); assertTrue(started.await(2, TimeUnit.SECONDS));
        try {
            assertThrows(IllegalArgumentException.class, () -> service.start("runtime:test"));
            PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings(); settings.setDirectory(Files.createDirectory(temporary.resolve("another")).toString());
            assertThrows(IllegalArgumentException.class, () -> repository.configure(settings));
        } finally { finish.countDown(); }
        assertEquals("FAILED", await().get("state")); waitIdle(); assertEquals(0, repository.overview().get("activeTasks"));
    }
    private Map<String, Object> await() throws Exception {
        for (int i = 0; i < 300; i++) { Map<String, Object> job = service.list().get(0); if (!"RUNNING".equals(job.get("state"))) return job; Thread.sleep(10); }
        throw new AssertionError("migration did not finish");
    }
    private void waitIdle() throws Exception {
        for (int i = 0; i < 100 && !Integer.valueOf(0).equals(repository.overview().get("activeTasks")); i++) Thread.sleep(10);
    }
}
