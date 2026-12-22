package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 基础镜像离线传输、运行兼容性、并发限制及失败清理测试
 */
class PythonBaseImageServiceTest {
    @TempDir Path temp;
    private RuntimeCommandRunner runner;
    private PythonBaseImageService service;
    private boolean missing;
    private String metadata;
    private static final String IMAGE = PythonBaseImageService.DEFAULT_IMAGE;

    @BeforeEach
    void setup() {
        runner = mock(RuntimeCommandRunner.class);
        service = new PythonBaseImageService(runner, new ProjectResourceStorage(temp.toString()), new ObjectMapper());
        metadata = "[{\"Id\":\"sha256:fixture\",\"RepoTags\":[\"" + IMAGE + "\"],\"Os\":\"linux\",\"Architecture\":\"amd64\",\"Size\":1234,\"Config\":{\"Labels\":{\"io.pywork.runtime\":\"2\",\"io.pywork.uv.version\":\"0.13.7\"}}}]";
        when(runner.run(anyList(), any(), anyInt())).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            if (command.get(1).equals("info")) return result(0, "linux/x86_64");
            if (command.get(2).equals("inspect")) return result(missing ? 1 : 0, missing ? "No such image" : metadata);
            if (command.get(2).equals("save")) Files.write(java.nio.file.Paths.get(command.get(4)), "docker-archive".getBytes(StandardCharsets.UTF_8));
            return result(0, "Loaded image: " + IMAGE);
        });
    }

    @AfterEach
    void cleanup() { service.close(); }

    @Test
    void checksMissingDockerMissingImageLabelsAndArchitectureWithoutRunningContainers() {
        assertEquals(true, service.inspect(null).get("ready"));
        missing = true;
        assertEquals(false, service.inspect(null).get("present"));
        missing = false;
        metadata = metadata.replace("0.13.7", "0.12.0");
        assertEquals(false, service.inspect(null).get("ready"));
        metadata = metadata.replace("amd64", "arm64");
        assertTrue(service.inspect(null).get("message").toString().contains("CPU"));
        when(runner.run(eq(Arrays.asList("docker", "info", "--format", "{{.OSType}}/{{.Architecture}}")), isNull(), eq(15)))
                .thenReturn(result(1, "permission denied"));
        assertEquals(false, service.inspect(null).get("dockerAvailable"));
        verify(runner, never()).run(argThat(command -> command.contains("run") || command.contains("pull")), any(), anyInt());
    }

    @Test
    void importsArmArchiveUnderAliasWithoutLoadingOriginalTag() throws Exception {
        String alias = IMAGE + "-arm64";
        metadata = metadata.replace(IMAGE, alias).replace("amd64", "arm64");
        when(runner.run(argThat(command -> command.contains("load")), any(), anyInt())).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            try (TarArchiveInputStream archive = new TarArchiveInputStream(Files.newInputStream(java.nio.file.Paths.get(command.get(4))))) {
                TarArchiveEntry entry;
                while ((entry = archive.getNextEntry()) != null) {
                    if (!"manifest.json".equals(entry.getName())) continue;
                    com.fasterxml.jackson.databind.JsonNode manifest = new ObjectMapper().readTree(archive);
                    assertEquals(alias, manifest.get(0).path("RepoTags").get(0).asText());
                    assertEquals(1, manifest.get(0).path("RepoTags").size());
                    return result(0, "Loaded image: " + alias);
                }
            }
            return result(1, "manifest missing");
        });
        Map<String, Object> started = service.startArmBuildImport(null, armArchive("arm64"));
        Map<String, Object> finalState = waitForImport(started);
        assertEquals("SUCCESS", finalState.get("state"), finalState.toString());
        assertEquals(true, finalState.get("armBuild"));
        assertEquals(true, service.inspectArmBuild(null).get("ready"));
    }

    @Test
    void rejectsIncompatibleArmArchiveBeforeCallingDockerLoad() throws Exception {
        Map<String, Object> result = waitForImport(service.startArmBuildImport(null, armArchive("amd64")));
        assertEquals("FAILED", result.get("state"), result.toString());
        assertTrue(result.get("message").toString().contains("ARM64"));
        verify(runner, never()).run(argThat(command -> command.contains("load")), any(), anyInt());
    }

    private Map<String, Object> waitForImport(Map<String, Object> job) throws InterruptedException {
        for (int i = 0; i < 200 && "RUNNING".equals(job.get("state")); i++) {
            Thread.sleep(10);
            job = service.status((String) job.get("id"));
        }
        return job;
    }

    @Test
    void importsDbxOnlyFromDedicatedArchive() throws Exception {
        MockMultipartFile mixed = imageArchive("amd64", "shipyard-dbx:latest", "other:test");
        Map<String, Object> rejected = waitForImport(service.startDbxImport("mixed.tgz", mixed.getSize(), mixed.getInputStream()));
        assertEquals("FAILED", rejected.get("state"));
        verify(runner, never()).run(argThat(command -> command.contains("load")), any(), anyInt());

        MockMultipartFile dbx = imageArchive("amd64", "t8y2/dbx:latest");
        Map<String, Object> imported = waitForImport(service.startDbxImport("dbx.tgz", dbx.getSize(), dbx.getInputStream()));
        assertEquals("SUCCESS", imported.get("state"), imported.toString());
        verify(runner).run(argThat(command -> command.contains("load") && command.get(4).endsWith("dbx-image.tar")), any(), anyInt());
    }

    private MockMultipartFile armArchive(String arch) throws Exception {
        return imageArchive(arch, IMAGE, "unrelated:test");
    }

    private MockMultipartFile imageArchive(String arch, String... tags) throws Exception {
        String config = "blobs/sha256/" + new String(new char[64]).replace('\0', 'a');
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream archive = new TarArchiveOutputStream(new GZIPOutputStream(bytes))) {
            archiveEntry(archive, config, "{\"os\":\"linux\",\"architecture\":\"" + arch
                    + "\",\"config\":{\"Labels\":{\"io.pywork.runtime\":\"2\",\"io.pywork.uv.version\":\"0.13.7\"}}}");
            archiveEntry(archive, "manifest.json", "[{\"Config\":\"" + config + "\",\"RepoTags\":" + new ObjectMapper().writeValueAsString(tags)
                    + ",\"Layers\":[]}]");
        }
        return new MockMultipartFile("file", "runtime.tar.gz", "application/gzip", new ByteArrayInputStream(bytes.toByteArray()));
    }

    private static void archiveEntry(TarArchiveOutputStream archive, String name, String content) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(bytes.length);
        archive.putArchiveEntry(entry);
        archive.write(bytes);
        archive.closeArchiveEntry();
    }

    @Test
    void listsTaggedRuntimeChoicesEvenWhenComposeIsMissing() {
        when(runner.run(eq(Arrays.asList("docker", "version", "--format", "{{.Server.Version}}")), isNull(), eq(10)))
                .thenReturn(result(0, "29.10.0\n"));
        when(runner.run(eq(Arrays.asList("docker", "compose", "version", "--short")), isNull(), eq(10)))
                .thenThrow(new IllegalStateException("Compose unavailable"));
        when(runner.run(argThat(command -> command.contains("ls") && command.contains("label=io.pywork.runtime=2")
                && command.contains("label=io.pywork.uv.version=0.13.7")), isNull(), eq(10)))
                .thenReturn(result(0, "registry/python:v2\r\n<none>:<none>\r\nregistry/python:v2\nlocal/runtime:1\n"));

        Map<String, Object> environment = service.environment();
        assertEquals("29.10.0", environment.get("engineVersion"));
        assertEquals("linux/amd64", environment.get("dockerPlatform"));
        assertEquals("", environment.get("composeVersion"));
        assertEquals(Arrays.asList("local/runtime:1", "registry/python:v2"), environment.get("images"));
    }

    @Test
    void acceptsNativeArmImageAndSeparatesDaemonFromJvmArchitecture() {
        when(runner.run(eq(Arrays.asList("docker", "info", "--format", "{{.OSType}}/{{.Architecture}}")), isNull(), eq(15)))
                .thenReturn(result(0, "WARNING: fixture\nlinux/aarch64"));
        assertEquals(false, service.inspect(null).get("ready"));
        metadata = metadata.replace("amd64", "arm64");
        Map<String, Object> inspected = service.inspect(null);
        assertEquals(true, inspected.get("ready"));
        assertEquals("linux/arm64", inspected.get("targetPlatform"));
        assertEquals(DockerRuntimePlatform.architecture(System.getProperty("os.arch")), service.environment().get("hostArchitecture"));
        assertEquals("linux/arm64", service.environment().get("dockerPlatform"));
    }

    @Test
    void exportsBinaryArchiveAndRejectsDownloadUntilTaskSucceeds() throws Exception {
        Map<String, Object> started = service.startExport(IMAGE);
        String id = started.get("id").toString();
        assertEquals("SUCCESS", await(id).get("state"));
        assertEquals("docker-archive", new String(Files.readAllBytes(service.download(id)), StandardCharsets.UTF_8));
        assertEquals(14L, service.status(id).get("archiveSize"));
        verify(runner).run(eq(Arrays.asList("docker", "image", "save", "--output", service.download(id).toString(), IMAGE)), any(), eq(1800));
        assertThrows(IllegalArgumentException.class, () -> service.download("../unknown"));
    }

    @Test
    void importVerifiesRequestedImageAndDeletesStagedUpload() throws Exception {
        String id = service.startImport(IMAGE, archive()).get("id").toString();
        assertEquals("SUCCESS", await(id).get("state"));
        verify(runner).run(argThat(command -> command.size() == 5 && command.subList(0, 4).equals(Arrays.asList("docker", "image", "load", "--input"))), any(), eq(1800));
        assertThrows(IllegalArgumentException.class, () -> service.download(id));
        try (java.util.stream.Stream<Path> files = Files.walk(temp)) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tar")));
        }
    }

    @Test
    void loadedArchiveWithoutExpectedImageIsFailure() throws Exception {
        missing = true;
        String id = service.startImport(IMAGE, archive()).get("id").toString();
        Map<String, Object> job = await(id);
        assertEquals("FAILED", job.get("state"));
        assertTrue(job.get("message").toString().contains("指定镜像"));
        assertTrue(job.get("output").toString().contains("Loaded image"));
    }

    @Test
    void refusesConcurrentOperationsAndReportsDockerFailure() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(runner.run(argThat(command -> command.contains("load")), any(), eq(1800))).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return result(1, "invalid tar header");
        });
        String id = service.startImport(IMAGE, archive()).get("id").toString();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        try {
            assertThrows(IllegalArgumentException.class, () -> service.startExport(IMAGE));
            assertThrows(IllegalArgumentException.class, () -> service.download(id));
        } finally { release.countDown(); }
        assertEquals("FAILED", await(id).get("state"));
        assertTrue(service.status(id).get("output").toString().contains("invalid tar"));
    }

    @Test
    void rejectsUnrelatedArchiveEvenWhenExpectedImageAlreadyExists() throws Exception {
        when(runner.run(argThat(command -> command.contains("load")), any(), eq(1800)))
                .thenReturn(result(0, "Loaded image: unrelated/image:latest"));
        String id = service.startImport(IMAGE, archive()).get("id").toString();
        assertEquals("FAILED", await(id).get("state"));
        assertTrue(service.status(id).get("message").toString().contains("未包含指定"));
    }

    @Test
    void keepsOnlyFiveCompletedTasksAndCleansEvictedArchives() throws Exception {
        String first = service.startExport(IMAGE).get("id").toString();
        await(first);
        Path firstArchive = service.download(first);
        for (int index = 0; index < 5; index++) await(service.startExport(IMAGE).get("id").toString());
        assertEquals(5, service.list().size());
        assertFalse(Files.exists(firstArchive));
        assertThrows(IllegalArgumentException.class, () -> service.status(first));
    }

    @Test
    void rejectsUnsafeReferencesEmptyOrNonArchiveUploadsAndUnknownTasks() {
        assertThrows(IllegalArgumentException.class, () -> service.inspect("--help"));
        assertThrows(IllegalArgumentException.class, () -> service.startExport("name;touch /tmp/a"));
        assertThrows(IllegalArgumentException.class, () -> service.startImport(IMAGE, new MockMultipartFile("file", "x.zip", "application/zip", new byte[] {1})));
        assertThrows(IllegalArgumentException.class, () -> service.startImport(IMAGE, new MockMultipartFile("file", "x.tar", "application/octet-stream", new byte[0])));
        assertThrows(IllegalArgumentException.class, () -> service.status("missing"));
        MockMultipartFile oversized = mock(MockMultipartFile.class);
        when(oversized.getOriginalFilename()).thenReturn("large.tar");
        when(oversized.isEmpty()).thenReturn(false);
        when(oversized.getSize()).thenReturn(4L * 1024 * 1024 * 1024 + 1);
        assertThrows(IllegalArgumentException.class, () -> service.startImport(IMAGE, oversized));
        assertTrue(service.list().isEmpty());
        verifyNoInteractions(runner);
    }

    private Map<String, Object> await(String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Map<String, Object> status;
        do {
            status = service.status(id);
            if (!"RUNNING".equals(status.get("state"))) return status;
            TimeUnit.MILLISECONDS.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("后台镜像任务未结束");
        return status;
    }
    private MockMultipartFile archive() { return new MockMultipartFile("file", "base.tar.gz", "application/gzip", new byte[] {1, 2, 3}); }
    private RuntimeCommandRunner.Result result(int code, String output) { return new RuntimeCommandRunner.Result(code, output); }
}
