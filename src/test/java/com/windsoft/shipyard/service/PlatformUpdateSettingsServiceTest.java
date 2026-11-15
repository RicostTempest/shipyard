package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.entity.DeployConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Paths;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xiesong
 * @date 2026-08-13
 * @description 平台自身更新三字段配置映射与校验测试
 */
class PlatformUpdateSettingsServiceTest {

    private DeployConfigService configService;
    private PlatformUpdateSettingsService service;

    @BeforeEach
    void setUp() {
        configService = mock(DeployConfigService.class);
        service = new PlatformUpdateSettingsService(configService);
    }

    @Test
    void saveSettingsCreatesFixedInternalConfig() {
        when(configService.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.empty());
        when(configService.saveConfig(any())).thenAnswer(invocation -> invocation.getArgument(0));
        String uploadDirectory = Paths.get("C:/deploy/platform").toAbsolutePath().toString();
        String startupScript = Paths.get("C:/deploy/bin/start-platform.cmd").toAbsolutePath().toString();

        service.saveSettings(new PlatformUpdateSettings(
                "shipyard-server.jar",
                uploadDirectory,
                startupScript
        ));

        ArgumentCaptor<DeployConfig> captor = ArgumentCaptor.forClass(DeployConfig.class);
        verify(configService).saveConfig(captor.capture());
        DeployConfig config = captor.getValue();
        assertEquals(PlatformUpdateSettingsService.CONFIG_CODE, config.getCode());
        assertEquals("^\\Qshipyard-server.jar\\E$", config.getFilePattern());
        assertEquals(uploadDirectory, config.getDeployPath());
        assertEquals(startupScript, config.getCommand());
        assertEquals(DeployConfig.CommandExecutor.DIRECT.getCode(), config.getCommandExecutor());
    }

    @Test
    void saveSettingsRejectsNonJarArtifactName() {
        assertThrows(IllegalArgumentException.class, () -> service.saveSettings(
                new PlatformUpdateSettings("platform.zip", "C:/deploy/platform", "C:/deploy/start.cmd")
        ));
    }
}
