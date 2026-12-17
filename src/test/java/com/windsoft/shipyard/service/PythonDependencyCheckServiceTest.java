package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.ProjectProfile;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证离线检测的镜像固定、网络隔离、缺失项结果及失败清理
 */
class PythonDependencyCheckServiceTest {
    @TempDir Path temporary;
    PythonDependencyRepository repository;
    RuntimeCommandRunner runner;
    ProjectConsoleService console;
    ProjectReleaseService releases;
    PythonDependencyCheckService checks;
    @BeforeEach void setup() throws Exception {
        repository = new PythonDependencyRepository(temporary.resolve("settings.json").toString(), new ObjectMapper());
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings(); settings.setDirectory(Files.createDirectory(temporary.resolve("repository")).toString()); repository.configure(settings);
        runner = mock(RuntimeCommandRunner.class); console = mock(ProjectConsoleService.class); releases = mock(ProjectReleaseService.class);
        ProjectProfile profile = new ProjectProfile(); profile.setRuntime("PYTHON"); when(console.profile(1L)).thenReturn(profile);
        when(console.environment(1L, null)).thenReturn(Collections.singletonMap("PYTHON_IMAGE", "runtime:configured"));
        Path release = temporary.resolve("release.zip"); Files.write(release, new byte[]{1}); when(releases.download(1L, 2L)).thenReturn(release);
        when(runner.run(anyList(), isNull(), eq(30))).thenReturn(new RuntimeCommandRunner.Result(0, "sha256:" + String.join("", Collections.nCopies(64, "a")) + " linux arm64"));
        when(runner.run(argThat(command -> command != null && command.contains("info")), isNull(), eq(15)))
                .thenReturn(new RuntimeCommandRunner.Result(0, "linux/aarch64"));
        checks = new PythonDependencyCheckService(repository, releases, console, new ProjectResourceStorage(temporary.toString()), runner, new ObjectMapper());
    }
    @AfterEach void close() { checks.close(); }
    @Test void usesConfiguredImageAndReportsStructuredMissingPackagesOffline() throws Exception {
        when(runner.run(anyList(), isNull(), eq(900))).thenAnswer(call -> {
            List<String> command = call.getArgument(0);
            assertTrue(command.contains("linux/arm64")); assertTrue(command.contains("none")); assertTrue(command.contains("never")); assertTrue(command.contains("sha256:" + String.join("", Collections.nCopies(64, "a"))));
            assertTrue(command.stream().anyMatch(v -> v.endsWith("dst=/wheel-resources,readonly")));
            String work = command.stream().filter(v -> v.endsWith("dst=/work")).findFirst().orElseThrow(() -> new AssertionError("work mount missing"));
            Path directory = Paths.get(work.substring("type=bind,src=".length(), work.length() - ",dst=/work".length()));
            Files.write(directory.resolve("check-result.json"), "{\"state\":\"MISSING\",\"checked\":3,\"missing\":[{\"name\":\"demo\",\"version\":\"==1.0\",\"reason\":\"missing\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return new RuntimeCommandRunner.Result(0, "offline complete");
        });
        checks.start(1L, 2L, null); Map<String, Object> result = await();
        assertEquals("MISSING", result.get("state")); assertNotNull(result.get("result"));
        verify(runner).run(argThat(cmd -> cmd.contains("runtime:configured")), isNull(), eq(30));
    }
    @Test void failsTerminallyRedactsSecretsAndReleasesRepository() throws Exception {
        when(runner.run(anyList(), isNull(), eq(900))).thenReturn(new RuntimeCommandRunner.Result(1, "https://user:pass@example.invalid token=hidden"));
        checks.start(1L, 2L, "runtime:selected"); Map<String, Object> result = await();
        assertEquals("FAILED", result.get("state")); assertFalse(result.get("message").toString().contains("user:pass")); assertFalse(result.get("message").toString().contains("hidden"));
        for (int i = 0; i < 100 && !Integer.valueOf(0).equals(repository.overview().get("activeTasks")); i++) Thread.sleep(10);
        assertEquals(0, repository.overview().get("activeTasks"));
        verify(runner).run(argThat(cmd -> cmd.contains("rm") && cmd.contains("-f")), isNull(), eq(15));
    }
    @Test void rejectsNonPythonAndInvalidImageBeforeStartingContainer() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> checks.start(1L, 2L, "--privileged"));
        ProjectProfile profile = new ProjectProfile(); profile.setRuntime("JAVA"); when(console.profile(1L)).thenReturn(profile);
        assertThrows(IllegalArgumentException.class, () -> checks.start(1L, 2L, null)); verifyNoInteractions(runner);
    }
    @Test void rejectsX86ImageOnArmBeforeRunningDependencyChecks() throws Exception {
        when(runner.run(anyList(), isNull(), eq(30))).thenReturn(new RuntimeCommandRunner.Result(0,
                "sha256:" + String.join("", Collections.nCopies(64, "a")) + " linux amd64"));
        checks.start(1L, 2L, "runtime:x86");
        Map<String, Object> result = await();
        assertEquals("FAILED", result.get("state"));
        assertTrue(result.get("message").toString().contains("linux/amd64"));
        assertTrue(result.get("message").toString().contains("linux/arm64"));
        verify(runner, never()).run(argThat(command -> command != null && command.contains("run")), any(), anyInt());
    }
    private Map<String, Object> await() throws Exception {
        for (int i = 0; i < 200; i++) { Map<String, Object> result = checks.list().get(0); if (!"RUNNING".equals(result.get("state"))) return result; Thread.sleep(10); }
        throw new AssertionError("check did not finish");
    }
}
