package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 环境 ZIP 往返、预校验、权限和自更新顺序的回归测试
 */
class EnvironmentBundleServiceTest {
    @TempDir Path temp;
    private PythonBaseImageService images;
    private ProjectConsoleService console;
    private PlatformUpdateApplicationService update;
    private PlatformUpdateSettingsService settings;
    private PlatformBuildInformation build;
    private EnvironmentBundleService service;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void prepare() {
        images = mock(PythonBaseImageService.class);
        console = mock(ProjectConsoleService.class);
        update = mock(PlatformUpdateApplicationService.class);
        settings = mock(PlatformUpdateSettingsService.class);
        ObjectProvider<BuildProperties> properties = mock(ObjectProvider.class);
        build = spy(new PlatformBuildInformation(properties));
        service = new EnvironmentBundleService(mapper, new ProjectResourceStorage(temp.toString()), images, console, build, update, settings);
        when(images.dockerAvailable()).thenReturn(true);
        when(console.validateRoots(any())).thenAnswer(call -> call.getArgument(0));
    }

    @AfterEach
    void stop() { service.close(); }

    @Test
    void exportsAndImportsOnlySelectedPartsInDependencyOrder() throws Exception {
        ProjectConsoleSettings original = roots("/source/java", "/source/python");
        ProjectConsoleSettings destination = roots("/target/java", "/target/python");
        when(console.roots()).thenReturn(original);
        doAnswer(call -> {
            Files.write(call.getArgument(3), call.<String>getArgument(2).getBytes(StandardCharsets.UTF_8));
            return "linux/amd64";
        }).when(images).transferBundleImage(eq(false), anyBoolean(), anyString(), any(Path.class));
        Map<String, String> selection = new LinkedHashMap<>();
        selection.put("work-directories", "");
        selection.put("python-image", "runtime/python:v2");
        selection.put("java-image", "eclipse-temurin:8-jre");
        String exporting = id(service.export(selection, "operator", false));
        await(exporting, "operator", "SUCCESS");
        Path archive = service.download(exporting, "operator");
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            assertEquals("shipyard-environment.json", zip.entries().nextElement().getName());
            assertEquals(4, zip.size());
            assertNull(zip.getEntry("platform.jar"));
        }
        assertThrows(ResponseStatusException.class, () -> service.download(exporting, "someone-else"));

        String importing = id(service.preview(upload(Files.readAllBytes(archive)), "operator", false));
        Map<String, Object> preview = await(importing, "operator", "READY");
        assertEquals("/source/java", parts(preview).get(2).get("detail") instanceof Map
                ? ((Map<?, ?>) parts(preview).get(2).get("detail")).get("javaRoot") : null);
        verify(images, never()).transferBundleImage(eq(true), anyBoolean(), anyString(), any(Path.class));
        verify(console, never()).roots(any());
        when(images.nativePlatform()).thenReturn("linux/arm64");
        IllegalArgumentException mismatch = assertThrows(IllegalArgumentException.class, () -> service.apply(importing, "operator", false, destination));
        assertTrue(mismatch.getMessage().contains("linux/arm64"));
        assertEquals("READY", service.status(importing, "operator").get("state"));
        verify(images, never()).transferBundleImage(eq(true), anyBoolean(), anyString(), any(Path.class));
        when(images.nativePlatform()).thenReturn("linux/amd64");
        service.apply(importing, "operator", false, destination);
        await(importing, "operator", "SUCCESS");
        InOrder order = inOrder(images, console);
        order.verify(images).transferBundleImage(eq(true), eq(true), eq("eclipse-temurin:8-jre"), any(Path.class));
        order.verify(images).transferBundleImage(eq(true), eq(false), eq("runtime/python:v2"), any(Path.class));
        order.verify(console).roots(destination);
        verify(update, never()).upload(any(MultipartFile.class));
    }

    @Test
    void platformJarRequiresAdminAndReusesUpdateChannelAfterWorkDirectories() throws Exception {
        byte[] jar = platformJar();
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("platform.jar", jar);
        entries.put("work-directories.json", "{\"javaRoot\":\"/java\",\"pythonRoot\":\"/python\"}".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> available = new LinkedHashMap<>();
        available.put("configured", true);
        available.put("updateAllowed", true);
        when(update.status()).thenReturn(available);
        when(settings.getSettings()).thenReturn(new PlatformUpdateSettings("target.jar", "/srv", "sh start.sh"));
        DeploymentTaskStatus deployed = new DeploymentTaskStatus();
        deployed.setTaskId("self-update-task");
        when(update.upload(any())).thenAnswer(call -> {
            MultipartFile file = call.getArgument(0);
            assertEquals("target.jar", file.getOriginalFilename());
            assertArrayEquals(jar, file.getBytes());
            return deployed;
        });
        byte[] zip = archive(entries, false);
        String unauthorized = id(service.preview(upload(zip), "operator", false));
        assertTrue(await(unauthorized, "operator", "FAILED").get("message").toString().contains("admin"));
        verify(update, never()).upload(any());

        String allowed = id(service.preview(upload(zip), "admin", true));
        Map<String, Object> preview = await(allowed, "admin", "READY");
        assertEquals("work-directories", parts(preview).get(0).get("id"));
        assertEquals("2.1.0", ((Map<?, ?>) parts(preview).get(1).get("detail")).get("version"));
        assertThrows(ResponseStatusException.class, () -> service.apply(allowed, "admin", false, roots("/java", "/python")));
        ProjectConsoleSettings destination = roots("/java", "/python");
        service.apply(allowed, "admin", true, destination);
        assertEquals("self-update-task", await(allowed, "admin", "SUCCESS").get("platformTaskId"));
        InOrder order = inOrder(console, update);
        order.verify(update).beginEnvironmentImport();
        order.verify(console).roots(destination);
        order.verify(update).upload(any());
        verify(update).endEnvironmentImport();
    }

    @Test
    void scopedDirectoryImportAppliesOnlyDirectoriesFromMixedBundle() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("platform.jar", platformJar());
        entries.put("work-directories.json", "{\"javaRoot\":\"/java\",\"pythonRoot\":\"/python\"}".getBytes(StandardCharsets.UTF_8));
        String id = id(service.preview(upload(archive(entries, false)), "operator", false, "work-directories"));
        Map<String, Object> preview = await(id, "operator", "READY");
        assertEquals("work-directories", preview.get("importComponent"));
        assertEquals(1, parts(preview).size());
        ProjectConsoleSettings destination = roots("/java", "/python");
        service.apply(id, "operator", false, destination);
        await(id, "operator", "SUCCESS");
        verify(console).roots(destination);
        verify(update, never()).upload(any());
        verifyNoInteractions(images);
    }

    @Test
    void rejectsTamperedZipBeforeApplyingAnyComponent() throws Exception {
        String id = id(service.preview(upload(archive(Collections.singletonMap("platform.jar", platformJar()), true)), "admin", true));
        assertTrue(await(id, "admin", "FAILED").get("message").toString().contains("SHA-256"));
        assertThrows(IllegalArgumentException.class, () -> service.apply(id, "admin", true, roots("/java", "/python")));
        verifyNoInteractions(images, console, update);
    }

    private ProjectConsoleSettings roots(String javaRoot, String pythonRoot) {
        ProjectConsoleSettings result = new ProjectConsoleSettings();
        result.setJavaRoot(javaRoot);
        result.setPythonRoot(pythonRoot);
        return result;
    }

    private byte[] platformJar() throws Exception {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(bytes, manifest)) {
            entry(jar, "BOOT-INF/classes/com/windsoft/shipyard/ShipyardApplication.class", new byte[] { 1 });
            entry(jar, "BOOT-INF/classes/META-INF/build-info.properties",
                    "build.version=2.1.0\nbuild.time=2026-11-21T08:00:00Z\n".getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    private byte[] archive(Map<String, byte[]> entries, boolean tampered) throws Exception {
        java.util.ArrayList<Map<String, String>> declarations = new java.util.ArrayList<>();
        for (Map.Entry<String, byte[]> item : entries.entrySet()) {
            Path digestSource = Files.createTempFile(temp, "hash-", ".bin");
            Files.write(digestSource, tampered ? new byte[] { 0 } : item.getValue());
            Map<String, String> declaration = new LinkedHashMap<>();
            declaration.put("id", item.getKey().equals("platform.jar") ? "platform-jar" : "work-directories");
            declaration.put("sha256", ProjectResourceStorage.hash(digestSource));
            declarations.add(declaration);
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", "shipyard-environment");
        manifest.put("version", 1);
        manifest.put("components", declarations);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            entry(zip, "shipyard-environment.json", mapper.writeValueAsBytes(manifest));
            for (Map.Entry<String, byte[]> item : entries.entrySet()) entry(zip, item.getKey(), item.getValue());
        }
        return bytes.toByteArray();
    }

    private void entry(ZipOutputStream zip, String name, byte[] bytes) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private MockMultipartFile upload(byte[] archive) { return new MockMultipartFile("file", "environment.zip", "application/zip", archive); }
    private String id(Map<String, Object> job) { return job.get("id").toString(); }
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parts(Map<String, Object> job) { return (List<Map<String, Object>>) job.get("components"); }

    private Map<String, Object> await(String id, String owner, String expected) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            Map<String, Object> current = service.status(id, owner);
            if (Arrays.asList("SUCCESS", "READY", "FAILED").contains(current.get("state"))) {
                assertEquals(expected, current.get("state"), String.valueOf(current.get("message")));
                return current;
            }
            Thread.sleep(10);
        }
        fail("环境包任务未完成：" + id);
        return Collections.emptyMap();
    }
}
