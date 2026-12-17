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

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp;
    private DeployConfigService configService;
    private PlatformUpdateSettingsService service;
    private final ConsoleRelationalStore store=ConsoleStoreFixture.create();

    @BeforeEach
    void setUp() {
        configService = mock(DeployConfigService.class);
        service = new PlatformUpdateSettingsService(configService,
                store,
                new org.springframework.mock.env.MockEnvironment());
        service.initializeDefaults();
    }

    @Test
    void saveSettingsCreatesFixedInternalConfig() {
        when(configService.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.empty());
        when(configService.saveConfig(any())).thenAnswer(invocation -> invocation.getArgument(0));
        String uploadDirectory = Paths.get("C:/deploy/platform").toAbsolutePath().toString();
        String startupScript = "sh /home/ktwork/java/bin/shipyard-java-start.sh shipyard-server";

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
        assertEquals(uploadDirectory, config.getWorkingDirectory());
        assertEquals(DeployConfig.CommandExecutor.AUTO.getCode(), config.getCommandExecutor());
    }

    @Test
    void saveSettingsRejectsNonJarArtifactName() {
        assertThrows(IllegalArgumentException.class, () -> service.saveSettings(
                new PlatformUpdateSettings("platform.zip", "C:/deploy/platform", "C:/deploy/start.cmd")
        ));
    }
    @Test
    void firstStartupSnapshotSurvivesRestartAndNewDetectionInput() {
        PlatformUpdateSettings original = service.getStartupDefaults();
        PlatformUpdateSettingsService restarted = new PlatformUpdateSettingsService(configService,
                store,
                new org.springframework.mock.env.MockEnvironment().withProperty("app.platform-update.startup-script", temp.resolve("new-script.cmd").toString()));
        restarted.initializeDefaults();
        assertEquals(original.getArtifactName(), restarted.getStartupDefaults().getArtifactName());
        assertEquals(original.getUploadDirectory(), restarted.getSettings().getUploadDirectory());
        assertEquals(original.getStartupCommand(), restarted.getStartupDefaults().getStartupCommand());
    }

    @Test
    void persistedManualConfigurationWinsOverStartupDetection() {
        DeployConfig manual = new DeployConfig();
        manual.setFilePattern("^\\Qcustom-server.jar\\E$");
        manual.setDeployPath(temp.toString());
        manual.setCommand(temp.resolve("manual-start.cmd").toString());
        when(configService.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.of(manual));
        assertEquals("custom-server.jar", service.getSettings().getArtifactName());
        assertEquals(manual.getCommand(), service.getSettings().getStartupCommand());
    }

    @Test
    void explicitStartupScriptIsUsedOnlyForFirstSnapshot() {
        PlatformUpdateSettingsService first = new PlatformUpdateSettingsService(configService,
                ConsoleStoreFixture.create(),
                new org.springframework.mock.env.MockEnvironment().withProperty("app.platform-update.startup-script", temp.resolve("bootstrap.cmd").toString()));
        first.initializeDefaults();
        assertEquals(PlatformStartupCommand.fromLegacyScript(temp.resolve("bootstrap.cmd").toString(),
                first.getSettings().getArtifactName(), first.getSettings().getUploadDirectory()), first.getSettings().getStartupCommand());
    }

    @Test
    void fullCommandWithQuotedArgumentsIsPreservedOnSaveAndRead() {
        when(configService.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.empty());
        String command = "sh \"/srv/deploy tools/shipyard-java-start.sh\" shipyard-server --profile=prod";
        PlatformUpdateSettings saved = service.saveSettings(new PlatformUpdateSettings("shipyard-server.jar", temp.toString(), command));
        ArgumentCaptor<DeployConfig> captor = ArgumentCaptor.forClass(DeployConfig.class);
        verify(configService).saveConfig(captor.capture());
        when(configService.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.of(captor.getValue()));
        assertEquals(command, saved.getStartupCommand());
        assertEquals(command, service.getSettings().getStartupCommand());
    }

    @Test
    void legacyDirectScriptIsReturnedAsEquivalentCommandWithoutChangingStoredConfig() {
        DeployConfig legacy = new DeployConfig();
        legacy.setFilePattern("^\\Qshipyard-server.jar\\E$");
        legacy.setDeployPath(temp.toString());
        legacy.setCommand(temp.resolve("start platform.cmd").toString());
        legacy.setCommandExecutor("DIRECT");
        when(configService.getConfigByCode(PlatformUpdateSettingsService.CONFIG_CODE)).thenReturn(Optional.of(legacy));
        assertEquals(PlatformStartupCommand.fromLegacyScript(legacy.getCommand(), "shipyard-server.jar", temp.toString()), service.getSettings().getStartupCommand());
        org.mockito.Mockito.verify(configService, org.mockito.Mockito.never()).saveConfig(any());
    }

    @Test
    void explicitStartupCommandTakesPrecedenceOverLegacyScript() {
        String command = "sh /home/ktwork/java/bin/shipyard-java-start.sh shipyard-server";
        PlatformUpdateSettingsService first = new PlatformUpdateSettingsService(configService, ConsoleStoreFixture.create(),
                new org.springframework.mock.env.MockEnvironment().withProperty("app.platform-update.startup-command", command)
                        .withProperty("app.platform-update.startup-script", temp.resolve("old.cmd").toString()));
        first.initializeDefaults();
        assertEquals(command, first.getSettings().getStartupCommand());
    }

    @Test
    void rejectsEmptyMultilineCommandsAndRelativeUploadDirectory() {
        for (String command : new String[]{"", "sh start.sh\nwhoami", "sh start.sh\rwhoami", "sh\u0000start", "sh\tstart"}) {
            assertThrows(IllegalArgumentException.class, () -> service.saveSettings(new PlatformUpdateSettings("shipyard.jar", temp.toString(), command)));
        }
        assertThrows(IllegalArgumentException.class, () -> service.saveSettings(new PlatformUpdateSettings("shipyard.jar", "relative/path", "sh start.sh")));
    }

    @Test
    void persistedAbsoluteCommandIsNotReinterpretedAsLegacyScriptAfterRestart() {
        ConsoleRelationalStore defaults = ConsoleStoreFixture.create();
        String command = temp.resolve("shipyard-start.cmd").toString();
        PlatformUpdateSettingsService first = new PlatformUpdateSettingsService(configService, defaults,
                new org.springframework.mock.env.MockEnvironment().withProperty("app.platform-update.startup-command", command));
        first.initializeDefaults();
        PlatformUpdateSettingsService restarted = new PlatformUpdateSettingsService(configService, defaults,
                new org.springframework.mock.env.MockEnvironment());
        restarted.initializeDefaults();
        assertEquals(command, restarted.getStartupDefaults().getStartupCommand());
    }

}
