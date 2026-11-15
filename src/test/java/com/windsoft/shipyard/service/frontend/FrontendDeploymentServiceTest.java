package com.windsoft.shipyard.service.frontend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 前端预发布切换、保护文件与失败回滚测试
 */
class FrontendDeploymentServiceTest {

    private static final int ENTRY_PAIR_LENGTH = 2;

    @TempDir
    Path tempDirectory;

    @Test
    void deployPreservesServerConfigAndRemovesStaleFiles() throws IOException {
        Path target = tempDirectory.resolve("admin");
        Files.createDirectories(target);
        write(target.resolve("config.js"), "server-config");
        write(target.resolve("index.html"), "old-index");
        write(target.resolve("stale.js"), "stale");

        Path archive = createZip("release.zip", entries(
                "config.js", "package-config",
                "index.html", "new-index",
                "assets/app.js", "new-app"
        ));

        service().deploy(
                archive,
                target,
                Collections.singletonList("config.js"),
                "DEP001",
                null,
                null,
                () -> {
                }
        );

        assertEquals("server-config", read(target.resolve("config.js")));
        assertEquals("new-index", read(target.resolve("index.html")));
        assertEquals("new-app", read(target.resolve("assets/app.js")));
        assertFalse(Files.exists(target.resolve("stale.js")));
        assertTrue(Files.isDirectory(tempDirectory.resolve(".admin.DEP001.backup")));
    }

    @Test
    void deployRestoresPreviousVersionWhenPostCommandFails() throws IOException {
        Path target = tempDirectory.resolve("admin");
        Files.createDirectories(target);
        write(target.resolve("config.js"), "server-config");
        write(target.resolve("index.html"), "old-index");
        Path archive = createZip("release.zip", entries(
                "config.js", "package-config",
                "index.html", "new-index"
        ));

        assertThrows(FrontendDeploymentException.class, () -> service().deploy(
                archive,
                target,
                Collections.singletonList("config.js"),
                "DEP002",
                null,
                null,
                () -> {
                    throw new IllegalStateException("post command failed");
                }
        ));

        assertEquals("server-config", read(target.resolve("config.js")));
        assertEquals("old-index", read(target.resolve("index.html")));
        assertFalse(Files.exists(tempDirectory.resolve(".admin.DEP002.staging")));
    }

    @Test
    void deployUsesPackageProtectedFilesForFirstDeployment() throws IOException {
        Path target = tempDirectory.resolve("admin");
        Files.createDirectories(target);
        write(target.resolve("index.html"), "old-index");
        Path archive = createZip("release.zip", entries(
                "config.js", "package-config",
                "index.html", "new-index"
        ));

        service().deploy(
                archive,
                target,
                Collections.singletonList("config.js"),
                "DEP003",
                null,
                null,
                () -> {
                }
        );

        assertEquals("package-config", read(target.resolve("config.js")));
        assertEquals("new-index", read(target.resolve("index.html")));
        assertTrue(Files.isDirectory(tempDirectory.resolve(".admin.DEP003.backup")));
    }

    @Test
    void deployRejectsFirstDeploymentWhenPackageProtectedFileIsMissing() throws IOException {
        Path target = tempDirectory.resolve("admin");
        Path archive = createZip("release-missing-config.zip", entries(
                "index.html", "new-index"
        ));

        FrontendDeploymentException exception = assertThrows(FrontendDeploymentException.class, () -> service().deploy(
                archive,
                target,
                Collections.singletonList("config.js"),
                "DEP004",
                null,
                null,
                () -> {
                }
        ));

        assertTrue(exception.getUserMessage().contains("首次部署"));
        assertTrue(exception.getUserMessage().contains("config.js"));
        assertFalse(Files.exists(target));
    }

    @Test
    void deployDoesNotTreatMissingAdditionalProtectedFileAsFirstDeployment() throws IOException {
        Path target = tempDirectory.resolve("admin");
        Files.createDirectories(target);
        write(target.resolve("config.js"), "server-config");
        write(target.resolve("index.html"), "old-index");
        Path archive = createZip("release-missing-additional-config.zip", entries(
                "config.js", "package-config",
                "index.html", "new-index"
        ));

        FrontendDeploymentException exception = assertThrows(FrontendDeploymentException.class, () -> service().deploy(
                archive,
                target,
                Arrays.asList("config.js", "static/config.js"),
                "DEP005",
                null,
                null,
                () -> {
                }
        ));

        assertTrue(exception.getUserMessage().contains("static/config.js"));
        assertEquals("server-config", read(target.resolve("config.js")));
        assertEquals("old-index", read(target.resolve("index.html")));
    }

    @Test
    void validatorRejectsTraversalEntry() throws IOException {
        Path archive = createZip("unsafe.zip", Collections.singletonMap("../config.js", "unsafe"));

        assertThrows(FrontendDeploymentException.class,
                () -> validator().validate(archive, Collections.singletonList("config.js")));
    }

    @Test
    void validatorTreatsProtectedPathsCaseInsensitively() throws IOException {
        Path archive = createZip("case.zip", entries(
                "CONFIG.JS", "package-config",
                "index.html", "index"
        ));
        Path staging = tempDirectory.resolve("staging");
        Files.createDirectory(staging);
        FrontendArchiveValidator validator = validator();
        FrontendArchiveValidator.ArchiveManifest manifest = validator.validate(
                archive,
                Collections.singletonList("config.js")
        );

        validator.extract(archive, staging, manifest, null);

        assertFalse(Files.exists(staging.resolve("CONFIG.JS")));
        assertEquals("index", read(staging.resolve("index.html")));
    }

    private FrontendDeploymentService service() {
        return new FrontendDeploymentService(validator(), 2);
    }

    private FrontendArchiveValidator validator() {
        return new FrontendArchiveValidator(100, 10_000_000L, 5_000_000L, 1000D);
    }

    private Map<String, String> entries(String... values) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += ENTRY_PAIR_LENGTH) {
            result.put(values[i], values[i + 1]);
        }
        return result;
    }

    private Path createZip(String name, Map<String, String> entries) throws IOException {
        Path archive = tempDirectory.resolve(name);
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                output.putNextEntry(new ZipEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return archive;
    }

    private void write(Path path, String content) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
