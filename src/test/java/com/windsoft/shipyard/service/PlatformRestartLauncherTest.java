package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 自更新完整启动命令的执行参数、工作目录与失败恢复测试，不启动真实进程
 */
class PlatformRestartLauncherTest {
    @TempDir Path temp;
    private DeploymentAdmissionService admission;
    private PlatformRestartLauncher launcher;
    private Path jar;

    @BeforeEach
    void setUp() throws IOException {
        admission = mock(DeploymentAdmissionService.class);
        launcher = spy(new PlatformRestartLauncher(admission));
        jar = Files.write(temp.resolve("shipyard-server.jar"), new byte[]{1});
    }

    @AfterEach
    void tearDown() {
        launcher.shutdown();
    }

    @Test
    void shellReceivesExactCommandWithoutImplicitApplicationArguments() {
        String command = "sh '/home/deploy tools/shipyard-java-start.sh' shipyard-server --profile=prod";
        assertEquals(Arrays.asList("/bin/sh", "-c", command), PlatformStartupCommand.shellCommand(command, false));
        assertEquals(Arrays.asList("cmd.exe", "/d", "/s", "/c", command), PlatformStartupCommand.shellCommand(command, true));
        assertDoesNotThrow(() -> launcher.validateRestart(command, jar));
    }

    @Test
    void processUsesUploadDirectoryAndAppendsToUpdateLog() throws Exception {
        String command = "sh \"/srv/start scripts/shipyard-java-start.sh\" shipyard-server";
        Process fake = mock(Process.class);
        when(fake.waitFor()).thenReturn(0);
        doReturn(fake).when(launcher).startProcess(any());
        launcher.launch(command, jar);
        verify(fake, timeout(2000)).waitFor();
        ArgumentCaptor<ProcessBuilder> builder = ArgumentCaptor.forClass(ProcessBuilder.class);
        verify(launcher).startProcess(builder.capture());
        assertEquals(command, builder.getValue().command().get(builder.getValue().command().size() - 1));
        assertEquals(temp.toFile(), builder.getValue().directory());
        assertEquals(temp.resolve("quick-deploy-self-update.log").toFile(), builder.getValue().redirectOutput().file());
        assertEquals(ProcessBuilder.Redirect.Type.APPEND, builder.getValue().redirectOutput().type());
        assertTrue(builder.getValue().redirectErrorStream());
        verify(admission, never()).restartFailed();
    }

    @Test
    void missingShellOrFailedCommandReleasesAdmission() throws Exception {
        doThrow(new IOException("shell unavailable")).when(launcher).startProcess(any());
        launcher.launch("invalid-command --arg", jar);
        verify(admission).restartFailed();
    }

    @Test
    void nonzeroCommandExitReleasesAdmission() throws Exception {
        Process fake = mock(Process.class);
        when(fake.waitFor()).thenReturn(127);
        doReturn(fake).when(launcher).startProcess(any());
        launcher.launch("missing-command", jar);
        verify(admission, timeout(2000)).restartFailed();
    }

    @Test
    void invalidCommandOrMissingJarDoesNotScheduleRestart() {
        assertThrows(IllegalArgumentException.class, () -> launcher.scheduleRestart(" ", jar));
        assertThrows(IllegalArgumentException.class, () -> launcher.scheduleRestart("sh start.sh", temp.resolve("missing.jar")));
        assertThrows(IllegalArgumentException.class, () -> launcher.scheduleRestart("sh start.sh\nwhoami", jar));
        verifyNoInteractions(admission);
    }

    @Test
    void newJsonFieldAndLegacyAliasRoundTripAsStartupCommand() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PlatformUpdateSettings settings = mapper.readValue("{\"artifactName\":\"shipyard.jar\",\"uploadDirectory\":\"/srv\",\"startupScript\":\"sh start.sh app\"}", PlatformUpdateSettings.class);
        assertEquals("sh start.sh app", settings.getStartupCommand());
        assertEquals("sh start.sh app", mapper.readTree(mapper.writeValueAsBytes(settings)).get("startupCommand").asText());
        assertFalse(mapper.readTree(mapper.writeValueAsBytes(settings)).has("startupScript"));
    }
}
