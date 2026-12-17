package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.frontend.FrontendDeploymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 显式配置上传校验与后端兼容上传测试
 */
class UploadedFileServiceImplTest {

    @TempDir
    Path tempDirectory;

    private DeployConfigService deployConfigService;
    private FrontendDeploymentService frontendDeploymentService;
    private UploadedFileMapper uploadedFileMapper;
    private UploadedFileServiceImpl service;

    @BeforeEach
    void setUp() {
        deployConfigService = mock(DeployConfigService.class);
        frontendDeploymentService = mock(FrontendDeploymentService.class);
        uploadedFileMapper = mock(UploadedFileMapper.class);
        service = new UploadedFileServiceImpl(deployConfigService, frontendDeploymentService,
                new com.windsoft.shipyard.service.ProjectResourceStorage(tempDirectory.toString()),
                mock(com.windsoft.shipyard.service.RuntimeArtifactService.class));
        ReflectionTestUtils.setField(service, "baseMapper", uploadedFileMapper);
        when(uploadedFileMapper.findAllByConfigIdOrderByUploadTimeDesc(any()))
                .thenReturn(Collections.emptyList());
    }

    @Test
    void explicitConfigIdIsStoredForFrontendUpload() {
        DeployConfig config = config(12L, DeployConfig.DeployType.FRONTEND, ".*\\.zip$");
        when(deployConfigService.getConfigById(12L)).thenReturn(Optional.of(config));
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "admin-web.zip",
                "application/zip",
                "zip-content".getBytes()
        );

        UploadedFile uploaded = service.saveFile(file, 12L);

        assertEquals(12L, uploaded.getConfigId());
        assertEquals("admin-web.zip", uploaded.getName());
        verify(frontendDeploymentService).validateArchiveForUpload(any(Path.class));
        verify(uploadedFileMapper).insert(uploaded);
    }

    @Test
    void explicitConfigRejectsMismatchedFileNameBeforeSaving() {
        DeployConfig config = config(12L, DeployConfig.DeployType.FRONTEND, "admin-.*\\.zip$");
        when(deployConfigService.getConfigById(12L)).thenReturn(Optional.of(config));
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "other.zip",
                "application/zip",
                "zip-content".getBytes()
        );

        assertThrows(IllegalArgumentException.class, () -> service.saveFile(file, 12L));

        verify(uploadedFileMapper, never()).insert(any(UploadedFile.class));
        verify(frontendDeploymentService, never()).validateArchiveForUpload(any(Path.class));
    }

    @Test
    void legacyBackendUploadStillUsesFileNameMatching() {
        DeployConfig config = config(2L, DeployConfig.DeployType.BACKEND, ".*\\.jar$");
        when(deployConfigService.findMatchingConfig("application.jar")).thenReturn(config);
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "application.jar",
                "application/java-archive",
                "jar-content".getBytes()
        );

        UploadedFile uploaded = service.saveFile(file);

        assertEquals(2L, uploaded.getConfigId());
        verify(frontendDeploymentService, never()).validateArchiveForUpload(any(Path.class));
        verify(uploadedFileMapper).insert(uploaded);
    }

    private DeployConfig config(Long id, DeployConfig.DeployType deployType, String filePattern) {
        DeployConfig config = new DeployConfig();
        config.setId(id);
        config.setCode("project-" + id);
        config.setDeployType(deployType.getCode());
        config.setFilePattern(filePattern);
        return config;
    }
}
