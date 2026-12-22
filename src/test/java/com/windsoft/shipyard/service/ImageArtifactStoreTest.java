package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-12-17
 * @description 覆盖单标签归档、仓库迁移、恢复保护及本机 Docker 往返验证
 */
class ImageArtifactStoreTest {
    @TempDir Path temp;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String id = "sha256:" + String.join("", Collections.nCopies(64, "a"));
    private final String ref = "pywork/python-runtime:test-arm64";
    private final AtomicReference<String> local = new AtomicReference<>();
    private PythonDependencyRepository repository;
    private ImageArtifactStore store;
    private RuntimeCommandRunner runner;

    @BeforeEach void setup() throws Exception {
        repository = new PythonDependencyRepository(temp.resolve("settings.json").toString(), mapper);
        runner = mock(RuntimeCommandRunner.class);
        store = new ImageArtifactStore(repository, runner, mapper);
        local.set(id);
        when(runner.run(anyList(), isNull(), anyInt())).thenAnswer(invocation -> {
            List<String> args = invocation.getArgument(0);
            if (args.contains("inspect")) return local.get() == null
                    ? new RuntimeCommandRunner.Result(1, "Error: No such image: " + ref)
                    : new RuntimeCommandRunner.Result(0, local.get() + " linux/arm64 {\"io.shipyard.qemu.host.architecture\":\"amd64\"}");
            if (args.contains("save")) {
                Path file = Paths.get(args.get(args.indexOf("--output") + 1));
                try (TarArchiveOutputStream tar = new TarArchiveOutputStream(Files.newOutputStream(file))) {
                    byte[] data = ("[{\"RepoTags\":[\"" + ref + "\"],\"Config\":\"" + id.substring(7)
                            + ".json\",\"Layers\":[]}]").getBytes(StandardCharsets.UTF_8);
                    TarArchiveEntry manifest = new TarArchiveEntry("manifest.json");
                    manifest.setSize(data.length);
                    tar.putArchiveEntry(manifest);
                    tar.write(data);
                    tar.closeArchiveEntry();
                }
            } else if (args.contains("load")) local.set(id);
            else throw new AssertionError(args);
            return new RuntimeCommandRunner.Result(0, "");
        });
    }

    @Test void archiveSurvivesRelocationAndRestoresOnlyTheRequestedPlatform() throws Exception {
        store.captureLoaded("Loaded image: " + ref);
        ImageArtifactStore.Artifact item = store.capture(ref, id);
        assertEquals("amd64", item.getQemuHost());
        assertEquals(1, store.list().size());
        assertEquals(item.getSha256(), ProjectResourceStorage.hash(store.download(item.getSha256())));
        verify(runner, times(1)).run(argThat(args -> args.contains("save")), isNull(), eq(1800));
        Path migrated = temp.resolve("moved");
        repository.relocate(migrated.toString());
        for (int i = 0; i < 300 && "RUNNING".equals(repository.relocation().get("state")); i++) Thread.sleep(10);
        assertEquals("SUCCESS", repository.relocation().get("state"), repository.relocation().toString());
        assertTrue(Files.isRegularFile(migrated.resolve("images/" + item.getSha256() + ".tar")));
        local.set(null);
        store.ensurePresent(ref, "linux/amd64");
        assertNull(local.get());
        store.ensurePresent(ref, "linux/arm64");
        assertEquals(id, local.get());
        assertTrue(repository.packages().isEmpty());
    }

    @Test void corruptionAndTagConflictsFailClosed() throws Exception {
        ImageArtifactStore.Artifact item = store.capture(ref, id);
        local.set("sha256:" + id.substring(7).replace('a', 'b'));
        assertThrows(IllegalArgumentException.class, () -> store.restore(item.getSha256()));
        assertThrows(IllegalArgumentException.class, () -> store.restore("../index"));
        assertThrows(IllegalArgumentException.class, () -> store.capture("--help", id));
        local.set(null);
        Files.write(temp.resolve("dependency-repository/images/" + item.getSha256() + ".tar"), new byte[]{1});
        assertThrows(IOException.class, () -> store.download(item.getSha256()));
        assertThrows(IOException.class, () -> store.ensurePresent(ref, "linux/arm64"));
        verify(runner, never()).run(argThat(args -> args.contains("load")), isNull(), eq(1800));
    }

    @Test @EnabledIfSystemProperty(named = "shipyard.test.localArmImage", matches = ".+")
    void realDockerRoundTrip() throws Exception {
        String source = System.getProperty("shipyard.test.localArmImage");
        String base = "shipyard-local-test/runtime:" + UUID.randomUUID();
        String tag = base + "-arm64";
        RuntimeCommandRunner docker = new RuntimeCommandRunner();
        try {
            ImageArtifactStore real = new ImageArtifactStore(repository, docker, mapper);
            assertEquals(0, docker.run(java.util.Arrays.asList("docker","tag",source,tag), null, 30).getExitCode());
            real.captureExisting(tag);
            assertEquals(1, real.list().size());
            assertEquals(0, docker.run(java.util.Arrays.asList("docker","image","rm","--no-prune",tag), null, 30).getExitCode());
            assertEquals(real.list().get(0).getImageId(), real.resolvePython(base, "linux/arm64").id);
        } finally {
            docker.run(java.util.Arrays.asList("docker","image","rm","--no-prune",tag), null, 30);
            docker.close();
        }
    }
}
