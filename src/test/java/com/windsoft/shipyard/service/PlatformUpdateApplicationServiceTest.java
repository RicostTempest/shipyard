package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import java.io.ByteArrayOutputStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 平台更新上传的空闲约束、包验证与失败清理测试，不执行真实重启
 */
class PlatformUpdateApplicationServiceTest {
    @TempDir Path temp;
    private DeploymentAdmissionService admission;
    private PlatformUpdateSettingsService settings;
    private DeployConfigService configs;
    private UploadedFileService files;
    private DeploymentTaskService tasks;
    private PlatformDatabaseUpgrade databaseUpgrade;
    private PlatformUpdateApplicationService service;

    @BeforeEach
    void setUp() throws Exception {
        admission = mock(DeploymentAdmissionService.class); settings = mock(PlatformUpdateSettingsService.class);
        configs = mock(DeployConfigService.class); files = mock(UploadedFileService.class); tasks = mock(DeploymentTaskService.class);
        databaseUpgrade = mock(PlatformDatabaseUpgrade.class);
        service = new PlatformUpdateApplicationService(admission, settings, configs, files, tasks, databaseUpgrade);
        String command = "sh /home/ktwork/java/bin/shipyard-java-start.sh shipyard-server";
        when(settings.getSettings()).thenReturn(new PlatformUpdateSettings("shipyard.jar", temp.toString(), command));
        DeployConfig config = new DeployConfig(); config.setId(7L);
        when(configs.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.of(config));
    }

    @Test
    void busyUploadAndConfigurationSaveAreRejectedBeforeWriting() {
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT, "busy")).when(admission).requireUpdateAllowed();
        assertThrows(ResponseStatusException.class, () -> service.upload(new MockMultipartFile("file", "shipyard.jar", "application/java-archive", new byte[]{1})));
        assertThrows(ResponseStatusException.class, () -> service.save(new PlatformUpdateSettings()));
        verifyNoInteractions(files, tasks); verify(settings, never()).saveSettings(any());
    }

    @Test
    void rejectsWrongNameAndEmptyCommandWithoutSavingFile() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> service.upload(new MockMultipartFile("file", "other.jar", "application/java-archive", new byte[]{1})));
        when(settings.getSettings()).thenReturn(new PlatformUpdateSettings("shipyard.jar", temp.toString(), " "));
        assertThrows(IllegalArgumentException.class, () -> service.upload(new MockMultipartFile("file", "shipyard.jar", "application/java-archive", new byte[]{1})));
        verifyNoInteractions(files, tasks);
    }

    @Test
    void invalidJarIsCleanedAndDoesNotStartDeployment() throws Exception {
        stored(Files.write(temp.resolve("bad.jar"), new byte[]{1, 2}));
        assertThrows(java.io.IOException.class, () -> service.upload(new MockMultipartFile("file", "shipyard.jar", "application/java-archive", new byte[]{1})));
        verify(files).deleteFile(9L); verifyNoInteractions(tasks);
    }

    @Test
    void ordinaryJarWithoutPlatformEntrypointIsRejected() throws Exception {
        stored(jar(false));
        assertThrows(IllegalArgumentException.class, () -> service.upload(new MockMultipartFile("file", "shipyard.jar", "application/java-archive", new byte[]{1})));
        verify(files).deleteFile(9L); verifyNoInteractions(tasks);
    }

    @Test
    void validPackageOnlySubmitsAsyncTaskAndDoesNotRestartInRequest() throws Exception {
        Path candidate = jar(true);
        stored(candidate);
        DeploymentTaskStatus task = new DeploymentTaskStatus();
        when(tasks.startDeployment(9L, 7L)).thenReturn(task);
        assertSame(task, service.upload(new MockMultipartFile("file", "shipyard.jar", "application/java-archive", new byte[]{1})));
        verify(admission).requireUpdateAllowed(); verify(files, never()).deleteFile(any());
        verify(databaseUpgrade).validatePlan(candidate);
    }

    @Test
    void packageWithoutMigrationManifestIsRejectedBeforeQueuing() throws Exception {
        Path candidate = jar(true);
        stored(candidate);
        doThrow(new java.io.IOException("missing migrations")).when(databaseUpgrade).validatePlan(candidate);
        assertThrows(IllegalArgumentException.class, () -> service.upload(
                new MockMultipartFile("file", "shipyard.jar", "application/java-archive", new byte[]{1})));
        verify(files).deleteFile(9L);
        verifyNoInteractions(tasks);
    }

    @Test
    void submissionFailureDeletesOrphanedArtifact() throws Exception {
        stored(jar(true));
        when(tasks.startDeployment(9L, 7L)).thenThrow(new IllegalStateException("queue failed"));
        assertThrows(IllegalStateException.class, () -> service.upload(new MockMultipartFile("file", "shipyard.jar", "application/java-archive", new byte[]{1})));
        verify(files).deleteFile(9L);
    }

    @Test
    void invalidUploadDirectoryDoesNotStoreArtifact() {
        when(settings.getSettings()).thenReturn(new PlatformUpdateSettings("shipyard.jar", temp.resolve("missing").toString(), "sh start.sh shipyard"));
        assertThrows(IllegalArgumentException.class, () -> service.upload(new MockMultipartFile("file", "shipyard.jar", "application/java-archive", new byte[]{1})));
        verifyNoInteractions(files, tasks);
    }

    private void stored(Path path) {
        UploadedFile artifact = new UploadedFile(); artifact.setId(9L); artifact.setPath(path.toString());
        when(files.saveFile(any(), any())).thenReturn(artifact);
    }
    private Path jar(boolean platform) throws Exception {
        Manifest manifest = new Manifest(); manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        Path file = temp.resolve("fixture.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file), manifest)) {
            out.putNextEntry(new JarEntry(platform ? "BOOT-INF/classes/com/windsoft/shipyard/ShipyardApplication.class" : "example.txt"));
            out.write(1); out.closeEntry();
        }
        return file;
    }
}
