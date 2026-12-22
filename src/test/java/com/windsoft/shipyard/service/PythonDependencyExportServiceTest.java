package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.ProjectConsoleSettings.ProjectProfile;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证依赖导出模式校验、镜像复用、失败终态与项目归属隔离
 */
class PythonDependencyExportServiceTest {
    @TempDir Path temp;
    ProjectReleaseService releases;
    ProjectConsoleService console;
    RuntimeCommandRunner runner;
    PythonDependencyExportService service;
    @BeforeEach void setup() throws Exception {
        releases=mock(ProjectReleaseService.class);console=mock(ProjectConsoleService.class);runner=mock(RuntimeCommandRunner.class);
        ProjectProfile profile=new ProjectProfile();profile.setRuntime("PYTHON");when(console.profile(1L)).thenReturn(profile);
        Map<String,String> env=new LinkedHashMap<>();env.put("PYTHON_IMAGE","runtime:test");env.put("PYTHON_ONLINE","true");when(console.environment(1L,null)).thenReturn(env);
        Path archive=temp.resolve("source.zip");Files.write(archive,new byte[]{80,75,3,4});when(releases.download(1L,2L)).thenReturn(archive);
        when(runner.run(argThat(command -> command != null && command.contains("info")), isNull(), eq(15)))
                .thenReturn(new RuntimeCommandRunner.Result(0, "linux/x86_64"));
        service=new PythonDependencyExportService(releases,console,new ProjectResourceStorage(temp.toString()),runner,2);
    }
    @AfterEach void close() { service.close(); }
    @Test void rejectsInvalidModeAndMissingBaseWithoutRunningContainers() {
        assertThrows(IllegalArgumentException.class,()->service.start(1L,2L,"WRONG",null));
        assertThrows(IllegalArgumentException.class,()->service.start(1L,2L,"DELTA",null));
        assertThrows(IllegalArgumentException.class,()->service.start(1L,2L,"DELTA",2L));
        assertThrows(IllegalArgumentException.class, () -> service.start(1L, 2L, "FULL", null, "linux/386"));
        assertThrows(IllegalArgumentException.class, () -> service.start(1L, 2L, "NONE", null, "linux/amd64"));
        verifyNoInteractions(runner);
    }
    @Test void explicitX86UsesAnAmd64ImageEvenOnAnArmDockerHost() throws Exception {
        configureRepository(false);
        String imageId = "sha256:" + String.join("", Collections.nCopies(64, "a"));
        when(runner.run(anyList(), isNull(), eq(15))).thenReturn(new RuntimeCommandRunner.Result(0, "linux/aarch64"));
        when(runner.run(anyList(), isNull(), eq(30))).thenReturn(new RuntimeCommandRunner.Result(0, imageId + " linux amd64"));
        when(runner.run(anyList(), isNull(), eq(900))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            String mount = command.stream().filter(value -> value.endsWith("dst=/work"))
                    .findFirst().orElseThrow(() -> new AssertionError("work mount missing"));
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            Files.write(work.resolve("result.zip"), new byte[]{80, 75, 3, 4});
            return new RuntimeCommandRunner.Result(0, "");
        });

        String id = (String) service.start(1L, 2L, "FULL", null, "linux/amd64").get("id");
        Map<String, Object> status = await(id);
        assertEquals("SUCCESS", status.get("state"), status.toString());
        assertEquals("source-full-amd64.zip", service.download(1L, id).getFileName().toString());
        verify(runner).run(argThat(command -> command.contains("--platform")
                && command.contains("linux/amd64") && command.contains(imageId)), isNull(), eq(900));
    }
    @Test void failedExportKeepsOnlyCompletedLockedWheels() throws Exception {
        PythonDependencyRepository repository = configureRepository(true);
        String imageId = "sha256:" + String.join("", Collections.nCopies(64, "a"));
        when(runner.run(anyList(), isNull(), eq(30))).thenReturn(new RuntimeCommandRunner.Result(0, imageId + " linux amd64"));
        when(runner.run(anyList(), isNull(), eq(900))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            String mount = command.stream().filter(value -> value.endsWith("dst=/work")).findFirst().get();
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            Path wheels = Files.createDirectory(work.resolve("downloaded"));
            String name = "demo_pkg-1.0-py3-none-any.whl";
            Path wheel = Files.write(wheels.resolve(name), PythonDependencyRepositoryTest.wheel("demo-pkg", "1.0", "demo"));
            Files.write(wheels.resolve("other_pkg-1.0-py3-none-any.whl"), PythonDependencyRepositoryTest.wheel("other-pkg", "1.0", "other"));
            String sha = ProjectResourceStorage.hash(wheel);
            Map<String,Object> entry = new HashMap<>();
            entry.put("fileName", name); entry.put("sha256", sha);
            entry.put("origin", "COLLECTED"); entry.put("sourceHashes", Collections.emptyList());
            Path receipts = Files.createDirectory(work.resolve("downloaded-receipts"));
            new com.fasterxml.jackson.databind.ObjectMapper().writeValue(receipts.resolve(sha + ".json").toFile(), entry);
            return new RuntimeCommandRunner.Result(1, "network error");
        });
        Map<String,Object> status = await((String)service.start(1L,2L,"FULL",null).get("id"));
        assertEquals("FAILED", status.get("state"));
        assertEquals(1, repository.packages().size(), status.toString());
        assertEquals("demo_pkg-1.0-py3-none-any.whl", repository.packages().get(0).getFileName());
    }

    @Test void exportFailureIsTerminalAndDoesNotExposeCredentials() throws Exception {
        configureRepository(true);
        String imageId="sha256:"+String.join("",Collections.nCopies(64,"a"));
        when(runner.run(anyList(),isNull(),eq(30))).thenReturn(new RuntimeCommandRunner.Result(0,imageId + " linux amd64"));
        when(runner.run(anyList(),isNull(),eq(900))).thenReturn(new RuntimeCommandRunner.Result(2,"ERROR https://user:pass@example.invalid/simple password=hidden"));
        Map<String,Object> accepted=service.start(1L,2L,"FULL",null);String id=(String)accepted.get("id");
        Map<String,Object> status=await(id);
        assertEquals("FAILED",status.get("state"));
        assertFalse(status.get("message").toString().contains("user:pass"));assertFalse(status.get("message").toString().contains("password=hidden"));
        assertThrows(IllegalArgumentException.class,()->service.status(999L,id));
        assertThrows(IllegalArgumentException.class,()->service.download(1L,id));
        verify(runner).run(argThat(cmd -> cmd.contains("--rm") && cmd.contains("never") && cmd.contains(imageId) && !cmd.contains("--network")),isNull(),eq(900));
    }
    @Test void dependencyExportRequiresRepositoryBeforeStartingDocker() throws Exception {
        String id = (String) service.start(1L, 2L, "FULL", null).get("id");
        Map<String,Object> status = await(id);
        assertEquals("FAILED", status.get("state"));
        assertTrue(status.get("message").toString().contains("请先配置受管 wheel 仓库"));
        verifyNoInteractions(runner);
    }
    @Test void dependencyFreeDownloadPreservesOriginalWithoutDocker() throws Exception {
        Path original=releases.download(1L,2L);
        try(java.util.zip.ZipOutputStream zip=new java.util.zip.ZipOutputStream(Files.newOutputStream(original))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("manifest.json"));
            zip.write("{\"format\":\"shipyard-release\",\"version\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        byte[] expected=Files.readAllBytes(original);
        String id=(String)service.start(1L,2L,"NONE",null).get("id");
        assertEquals("SUCCESS",await(id).get("state"));
        assertArrayEquals(expected,Files.readAllBytes(service.download(1L,id)));
        verifyNoInteractions(runner);
    }
    @Test void exportsShareTheRepositoryAndQueueWhenWorkersAreBusy() throws Exception {
        PythonDependencyRepository repository = configureRepository(false);
        String imageId = "sha256:" + String.join("", Collections.nCopies(64, "a"));
        when(runner.run(anyList(), isNull(), eq(30)))
                .thenReturn(new RuntimeCommandRunner.Result(0, imageId + " linux amd64"));
        Path source = releases.download(1L, 2L);
        when(releases.download(1L, 3L)).thenReturn(source);
        CountDownLatch firstTwoStarted = new CountDownLatch(2);
        CountDownLatch finishRunning = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        String wheelName = "demo_pkg-1.0-py3-none-any.whl";
        when(runner.run(anyList(), isNull(), eq(900))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            int run = runs.incrementAndGet();
            firstTwoStarted.countDown();
            if (!finishRunning.await(10, TimeUnit.SECONDS)) {
                return new RuntimeCommandRunner.Result(2, "test did not release workers");
            }
            String mount = command.stream().filter(value -> value.endsWith(",dst=/work"))
                    .findFirst().orElseThrow(() -> new AssertionError("work mount missing"));
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            Files.write(work.resolve("result.zip"), new byte[]{(byte) run});
            Path distributions = Files.createDirectory(work.resolve("downloaded-distributions"));
            Files.write(distributions.resolve(wheelName),
                    PythonDependencyRepositoryTest.wheel("demo-pkg", "1.0", "source-" + run));
            return new RuntimeCommandRunner.Result(0, "");
        });
        List<String> ids = new ArrayList<>();
        try {
            ids.add((String) service.start(1L, 2L, "FULL", null).get("id"));
            ids.add((String) service.start(1L, 3L, "DELTA", 2L, "linux/amd64").get("id"));
            assertTrue(firstTwoStarted.await(5, TimeUnit.SECONDS));
            Map<String, Object> queued = service.start(1L, 2L, "FULL", null);
            ids.add((String) queued.get("id"));
            assertEquals("等待空闲打包线程", queued.get("message"));
            assertEquals(2, runs.get());
        } finally {
            finishRunning.countDown();
        }
        Set<Path> results = new HashSet<>();
        int conflicts = 0;
        for (String id : ids) {
            Map<String, Object> result = await(id);
            assertEquals("SUCCESS", result.get("state"), result.toString());
            if (result.get("message").toString().contains("跳过 1 个")) conflicts++;
            results.add(service.download(1L, id));
        }
        assertEquals(3, runs.get());
        assertEquals(3, results.size());
        assertEquals(0, conflicts);
        assertEquals(3, repository.packages().size());
    }
    @Test void configuredRepositoryControlsOfflineExportAndCollectsVerifiedDistributions() throws Exception {
        PythonDependencyRepository repository = configureRepository(false);
        String imageId = "sha256:" + String.join("", Collections.nCopies(64, "a"));
        when(runner.run(anyList(), isNull(), eq(30))).thenReturn(new RuntimeCommandRunner.Result(0, imageId + " linux amd64"));
        when(runner.run(anyList(), isNull(), eq(900))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            assertTrue(command.contains("none")); assertTrue(command.contains("UV_CACHE_DIR=/tmp/shipyard-uv-cache"));
            assertFalse(command.stream().anyMatch(value -> value.endsWith("dst=/uv-cache,readonly")));
            String mount = command.stream().filter(value -> value.endsWith("dst=/work")).findFirst().orElseThrow(() -> new AssertionError("work mount missing"));
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            Files.write(work.resolve("result.zip"), new byte[]{80, 75, 3, 4});
            Files.write(Files.createDirectory(work.resolve("downloaded-distributions")).resolve("demo_pkg-1.0-py3-none-any.whl"), PythonDependencyRepositoryTest.wheel("demo-pkg", "1.0", "one"));
            return new RuntimeCommandRunner.Result(0, "verified");
        });
        String id = (String)service.start(1L, 2L, "FULL", null).get("id"); assertEquals("SUCCESS", await(id).get("state"));
        assertEquals("COLLECTED", repository.packages().get(0).getOrigin());
    }
    @Test void arm64ExportUsesRepositoryOnlinePolicyAndStoresDownloadedWheels() throws Exception {
        PythonDependencyRepository repository = configureRepository(true);
        Map<String, String> environment = new HashMap<>();
        environment.put("PYTHON_IMAGE", "runtime:test");
        environment.put("PYTHON_ONLINE", "false");
        when(console.environment(1L, null)).thenReturn(environment);
        String imageId = "sha256:" + String.join("", Collections.nCopies(64, "a"));
        when(runner.run(anyList(), isNull(), eq(30)))
                .thenReturn(new RuntimeCommandRunner.Result(0, imageId + " linux arm64 {\"io.pywork.runtime\":\"2\",\"io.pywork.uv.version\":\"0.13.7\"}"));
        when(runner.run(anyList(), isNull(), eq(900))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            assertTrue(command.contains("linux/arm64"));
            assertTrue(command.contains(imageId));
            assertFalse(command.contains("--network"));
            assertFalse(command.contains("--offline"));
            String mount = command.stream().filter(value -> value.endsWith("dst=/work"))
                    .findFirst().orElseThrow(() -> new AssertionError("work mount missing"));
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            Files.write(work.resolve("result.zip"), new byte[]{80, 75, 3, 4});
            Path distributions = Files.createDirectory(work.resolve("downloaded-distributions"));
            Files.write(distributions.resolve("demo_pkg-1.0-py3-none-any.whl"),
                    PythonDependencyRepositoryTest.wheel("demo-pkg", "1.0", "one"));
            return new RuntimeCommandRunner.Result(0, "verified");
        });

        String id = (String) service.start(1L, 2L, "FULL", null, "linux/arm64").get("id");
        Map<String, Object> status = await(id);
        assertEquals("SUCCESS", status.get("state"), status.toString());
        assertEquals("COLLECTED", repository.packages().get(0).getOrigin());
    }
    @Test void offlineExportPersistsTheBuiltWheelWithSourceProvenance() throws Exception {
        PythonDependencyRepository repository = configureRepository(false);
        String imageId = "sha256:" + String.join("", Collections.nCopies(64, "a"));
        String sourceHash = String.join("", Collections.nCopies(64, "b"));
        when(runner.run(anyList(), isNull(), eq(30))).thenReturn(new RuntimeCommandRunner.Result(0, imageId + " linux amd64"));
        when(runner.run(anyList(), isNull(), eq(900))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            String mount = command.stream().filter(value -> value.endsWith("dst=/work")).findFirst().get();
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            assertFalse(Files.exists(work.resolve("dependency-cache-migrate.py")));
            String name = "demo_pkg-1.0-py3-none-any.whl";
            Path wheel = Files.createDirectory(work.resolve("downloaded-distributions")).resolve(name);
            Files.write(wheel, PythonDependencyRepositoryTest.wheel("demo-pkg", "1.0", "cached"));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("fileName", name);
            entry.put("origin", "BUILT");
            entry.put("sha256", ProjectResourceStorage.hash(wheel));
            entry.put("sourceHashes", Collections.singletonList(sourceHash));
            new com.fasterxml.jackson.databind.ObjectMapper().writeValue(work.resolve("downloaded-wheel-provenance.json").toFile(),
                    Collections.singletonList(entry));
            Files.write(work.resolve("result.zip"), new byte[]{80, 75, 3, 4});
            return new RuntimeCommandRunner.Result(0, "verified");
        });
        String id = (String) service.start(1L, 2L, "FULL", null).get("id");
        Map<String, Object> status = await(id);
        assertEquals("SUCCESS", status.get("state"), status.toString());
        PythonDependencyRepository.PackageInfo wheel = repository.packages().get(0);
        assertEquals("BUILT", wheel.getOrigin());
        assertEquals(Collections.singletonList(sourceHash), wheel.getSourceHashes());
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameNameRepositoryConflictKeepsTheExportDownloadable(boolean recovered) throws Exception {
        PythonDependencyRepository repository = configureRepository(!recovered);
        String name = "demo_pkg-1.0-py3-none-any.whl";
        byte[] existing = PythonDependencyRepositoryTest.wheel("demo-pkg", "1.0", "existing");
        byte[] selected = PythonDependencyRepositoryTest.wheel("demo-pkg", "1.0", "selected");
        PythonDependencyRepository.PackageInfo original = repository.upload(
                new MockMultipartFile("file", name, "application/octet-stream", existing));
        String imageId = "sha256:" + String.join("", Collections.nCopies(64, "a"));
        byte[] result = {80, 75, 3, 4};
        when(runner.run(anyList(), isNull(), eq(30))).thenReturn(new RuntimeCommandRunner.Result(0, imageId + " linux amd64"));
        when(runner.run(anyList(), isNull(), eq(900))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            String mount = command.stream().filter(value -> value.endsWith("dst=/work")).findFirst().get();
            Path work = Paths.get(mount.substring("type=bind,src=".length(), mount.length() - ",dst=/work".length()));
            Path distributions = Files.createDirectory(work.resolve("downloaded-distributions"));
            Path wheel = Files.write(distributions.resolve(name), selected);
            Files.write(distributions.resolve("other_pkg-1.0-py3-none-any.whl"),
                    PythonDependencyRepositoryTest.wheel("other-pkg", "1.0", "other"));
            if (recovered) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("fileName", name);
                entry.put("origin", "BUILT");
                entry.put("sha256", ProjectResourceStorage.hash(wheel));
                entry.put("sourceHashes", Collections.singletonList(String.join("", Collections.nCopies(64, "b"))));
                new com.fasterxml.jackson.databind.ObjectMapper().writeValue(work.resolve("downloaded-wheel-provenance.json").toFile(),
                        Collections.singletonList(entry));
            }
            Files.write(work.resolve("result.zip"), result);
            return new RuntimeCommandRunner.Result(0, "verified");
        });

        String id = (String) service.start(1L, 2L, "FULL", null).get("id");
        Map<String, Object> status = await(id);
        assertEquals("SUCCESS", status.get("state"), status.toString());
        assertArrayEquals(result, Files.readAllBytes(service.download(1L, id)));
        assertArrayEquals(existing, Files.readAllBytes(repository.download(original.getId())));
        assertEquals(3, repository.packages().size());
        PythonDependencyRepository.PackageInfo variant = repository.packages().stream()
                .filter(item -> item.isVariant() && name.equals(item.getFileName())).findFirst().get();
        assertEquals(recovered ? "BUILT" : "COLLECTED", variant.getOrigin());
        assertArrayEquals(selected, Files.readAllBytes(repository.download(variant.getId())));
    }
    private PythonDependencyRepository configureRepository(boolean online) throws Exception {
        PythonDependencyRepository repository = new PythonDependencyRepository(temp.resolve("repository-settings.json").toString(), new com.fasterxml.jackson.databind.ObjectMapper());
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings();
        settings.setDirectory(Files.createDirectory(temp.resolve("repository")).toString());
        settings.setAutoPull(online);
        repository.configure(settings);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "repository", repository);
        return repository;
    }
    private Map<String,Object> await(String id) throws Exception {
        for(int attempt=0;attempt<100;attempt++){Map<String,Object> status=service.status(1L,id);if(!"RUNNING".equals(status.get("state")))return status;Thread.sleep(20);}
        throw new AssertionError("export did not finish");
    }
}
