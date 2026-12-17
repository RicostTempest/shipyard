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
    @Test void migratesWithReadonlyCacheAndPersistsProvenanceIdempotently() throws Exception {
        when(runner.run(anyList(), isNull(), eq(1800))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            assertTrue(command.contains("none")); assertTrue(command.contains("never"));
            assertTrue(command.stream().anyMatch(value -> value.endsWith("dst=/uv-cache,readonly")));
            String mount = command.stream().filter(value -> value.endsWith("dst=/work")).findFirst().get();
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            Files.createDirectory(work.resolve("wheels"));
            Path wheel = work.resolve("wheels/demo-1.0-py3-none-any.whl");
            Files.write(wheel, PythonDependencyRepositoryTest.wheel("demo", "1.0", "payload"));
            Map<String, Object> entry = new LinkedHashMap<>(); entry.put("fileName", wheel.getFileName().toString()); entry.put("sha256", ProjectResourceStorage.hash(wheel)); entry.put("sourceHashes", Collections.singletonList(String.join("", Collections.nCopies(64, "b"))));
            Map<String, Object> report = new LinkedHashMap<>(); report.put("entries", Collections.singletonList(entry)); report.put("unreferenced", 0); report.put("errors", Collections.emptyList());
            mapper.writeValue(work.resolve("migration-result.json").toFile(), report);
            return new RuntimeCommandRunner.Result(0, "complete");
        });
        service.start("runtime:test"); Map<String, Object> first = await(); assertEquals("SUCCESS", first.get("state"));
        assertEquals(1, ((Map<?, ?>)first.get("result")).get("imported"));
        PythonDependencyRepository.PackageInfo info = repository.packages().get(0); assertEquals("CACHE_REBUILT", info.getOrigin());
        assertEquals(1, info.getSourceHashes().size());
        Path mapping = repository.download(info.getId()).getParent().resolve(".shipyard-cache").resolve(info.getId() + ".json"); assertTrue(Files.isRegularFile(mapping));
        service.start("runtime:test"); Map<String, Object> second = await(); assertEquals(1, ((Map<?, ?>)second.get("result")).get("duplicate")); assertEquals(1, repository.packages().size());
        waitIdle(); repository.delete(info.getId()); assertFalse(Files.exists(mapping));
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
