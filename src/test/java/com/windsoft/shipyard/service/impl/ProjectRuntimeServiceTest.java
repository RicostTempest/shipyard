package com.windsoft.shipyard.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectRuntimeBindingRequest;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.ConsoleRelationalStore;
import com.windsoft.shipyard.service.ConsoleStoreFixture;
import com.windsoft.shipyard.service.DeploymentAdmissionService;
import com.windsoft.shipyard.service.ProjectConsoleService;
import com.windsoft.shipyard.service.ProjectResourceStorage;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import com.windsoft.shipyard.service.RuntimeCommandRunner;
import com.windsoft.shipyard.service.RuntimeArtifactService;
import com.windsoft.shipyard.service.RuntimeNativeAdapter;
import com.windsoft.shipyard.service.RuntimeOutputParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 运行管理身份校验、独立持久化与启停安全边界回归
 */
class ProjectRuntimeServiceTest {
    @TempDir Path temp;
    private DeployConfigService configs;
    private RuntimeNativeAdapter adapter;
    private RuntimeCommandRunner runner;
    private ProjectRuntimeService service;
    private final ConsoleRelationalStore store=ConsoleStoreFixture.create();
    private DeployConfig config;
    private ObjectMapper mapper;

    @BeforeEach
    void setup() {
        configs=mock(DeployConfigService.class);adapter=mock(RuntimeNativeAdapter.class);runner=mock(RuntimeCommandRunner.class);mapper=new ObjectMapper();
        config=new DeployConfig();config.setId(1L);config.setDeployType("BACKEND");config.setCommandExecutor("AUTO");
        when(configs.getConfigById(1L)).thenReturn(Optional.of(config));
        service=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,store);
    }
    private ProjectRuntimeBindingRequest request(String type,String id) {
        ProjectRuntimeBindingRequest request=new ProjectRuntimeBindingRequest();request.setType(type);request.setRuntimeId(id);return request;
    }
    private RuntimeNativeAdapter.Identity process(String fingerprint) { return new RuntimeNativeAdapter.Identity("23456",fingerprint,"RUNNING","UNKNOWN"); }
    private void bindProcess() throws Exception {
        when(adapter.process("23456")).thenReturn(process("original"));service.bind(1L,request("PROCESS","23456"));
    }
    @Test void unboundDoesNotInventHealthOrAllowControl() {
        ProjectRuntimeStatus result=service.status(1L);assertEquals("UNBOUND",result.getState());assertFalse(result.isCanStart());assertFalse(result.isCanStop());
    }
    @Test void persistsAndReloadsVerifiedIdentity() throws Exception {
        bindProcess();ProjectRuntimeService loaded=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,store);loaded.load();
        assertEquals("23456",loaded.status(1L).getRuntimeId());assertTrue(loaded.status(1L).isCanStop());
    }
    @Test void reusedPidCannotStartOrStop() throws Exception {
        bindProcess();when(adapter.process("23456")).thenReturn(process("reused"));
        assertEquals("IDENTITY_MISMATCH",service.status(1L).getState());assertThrows(ResponseStatusException.class,()->service.stop(1L));verify(adapter,never()).stopProcess(anyString(),anyString());
    }
    @Test void missingProcessAllowsOnlyExplicitStartCommand() throws Exception {
        bindProcess();when(adapter.process("23456")).thenReturn(null);
        assertEquals("STOPPED",service.status(1L).getState());assertFalse(service.status(1L).isCanStart());
    }
    @Test void stopRequestsOnlyVerifiedBoundPid() throws Exception {
        bindProcess();service.stop(1L);verify(adapter).stopProcess("23456","original");
    }
    @Test void dockerDaemonFailureIsUnknownNotStopped() throws Exception {
        String id="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id,"created","RUNNING","UNHEALTHY"));service.bind(1L,request("CONTAINER",id));
        assertEquals("UNHEALTHY",service.status(1L).getHealth());
        when(adapter.container(id)).thenThrow(new IllegalStateException("daemon unavailable"));
        assertEquals("UNKNOWN",service.status(1L).getState());assertFalse(service.status(1L).isCanStart());assertFalse(service.status(1L).isCanStop());
    }
    @Test void stoppedContainerStartsWithoutReplayingDeploymentScript() throws Exception {
        String id="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id,"created","STOPPED","UNKNOWN"));service.bind(1L,request("CONTAINER",id));service.start(1L);
        verify(adapter).controlContainer(id,"created",true);verifyNoInteractions(runner);
    }
    @Test void directDockerLaunchBindsContainerEvenWhenServiceHasAnOlderArtifact() throws Exception {
        String id = String.join("", java.util.Collections.nCopies(64, "c"));
        String name = "test-docker-run";
        String fingerprint = id + "|created";
        DeploymentAdmissionService admission = mock(DeploymentAdmissionService.class);
        when(admission.acquireExecution(1L)).thenReturn("ticket");
        ReflectionTestUtils.setField(service, "admission", admission);
        ReflectionTestUtils.setField(service, "storage", new ProjectResourceStorage(temp.toString()));
        RuntimeArtifactService artifacts = mock(RuntimeArtifactService.class);
        DeployHistory artifact = new DeployHistory();
        artifact.setFileId(7L);
        when(artifacts.current(1L)).thenReturn(artifact);
        ReflectionTestUtils.setField(service, "runtimeArtifacts", artifacts);
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id, fingerprint, "RUNNING", "UNKNOWN", name, ""));
        when(adapter.container(name)).thenReturn(new RuntimeNativeAdapter.Identity(id, fingerprint, "STOPPED", "UNKNOWN", name, ""));
        when(runner.run(anyList(), isNull(), eq(30))).thenAnswer(call -> {
            List<String> args = call.getArgument(0);
            assertEquals(Arrays.asList("docker", "run", "--detach", "--pull=never", "--name=shipyard-service-1"), args.subList(0, 5));
            Path cidFile = Paths.get(args.get(5).substring("--cidfile=".length()));
            Path defaultsFile = cidFile.resolveSibling("defaults.env");
            assertEquals("--env-file=" + defaultsFile, args.get(6));
            assertEquals(java.util.Collections.singletonList("TZ=UTC-8"), Files.readAllLines(defaultsFile, StandardCharsets.UTF_8));
            assertEquals(Arrays.asList("--name", name, "-e", "GREETING=hello world", "--dns-option", "timeout:1", "--env=TZ=UTC",
                    "--", "redis:7-alpine"), args.subList(7, args.size()));
            Files.write(cidFile, id.getBytes(StandardCharsets.UTF_8));
            return new RuntimeCommandRunner.Result(0, id);
        });
        assertThrows(IllegalArgumentException.class, () -> service.runDocker(1L, "docker run redis:7-alpine && echo unexpected"));
        assertThrows(IllegalArgumentException.class, () -> service.runDocker(1L, "docker run --env -- --cidfile elsewhere redis:7-alpine"));
        ProjectRuntimeStatus started = service.runDocker(1L, "docker run --name " + name
                + " -e 'GREETING=hello world' --dns-option timeout:1 --env=TZ=UTC -- redis:7-alpine");
        assertEquals("CONTAINER", started.getType());
        assertEquals(name, started.getRuntimeReference());
        assertNull(started.getArtifactFileId());
        assertTrue(started.isCanStart());
        service.load();
        service.start(1L);
        verify(adapter).controlContainer(id, fingerprint, true);
        verify(runner, times(1)).run(anyList(), isNull(), eq(30));
        verify(admission, times(3)).release("ticket");
    }
    @Test void dockerCommandCapturesCidReusesContainerAndReplacesItWhenOptionsChange() throws Exception {
        String image = System.getProperty("shipyard.test.dockerImage");
        org.junit.jupiter.api.Assumptions.assumeTrue(image != null && !image.isEmpty());
        String name = "shipyard-command-test-" + java.util.UUID.randomUUID();
        config.setDeployType("DOCKER_COMMAND");
        config.setDeployPath(temp.toString());
        String commandPrefix = "docker run --init --name " + name;
        String commandSuffix = " " + image + " sleep 60";
        config.setCommand(commandPrefix + commandSuffix);
        Files.write(temp.resolve("user.env"), java.util.Collections.singletonList("TZ=UTC"), StandardCharsets.UTF_8);
        try {
            runWithRealRuntime((real, commands) -> {
                ProjectRuntimeStatus first = real.start(1L);
                assertTrue(first.getRuntimeId().matches("[a-f0-9]{64}"));
                assertEquals("RUNNING", first.getState());
                assertContainerOffset(commands, first, "+0800");
                real.load();
                assertEquals(first.getRuntimeId(), real.restartConfigured(1L).getRuntimeId());
                assertEquals("STOPPED", real.stop(1L).getState());
                assertEquals(first.getRuntimeId(), real.start(1L).getRuntimeId());
                config.setCommand(commandPrefix + " --env-file user.env" + commandSuffix);
                ProjectRuntimeStatus replacement = real.restartConfigured(1L);
                assertNotEquals(first.getRuntimeId(), replacement.getRuntimeId());
                assertEquals("RUNNING", replacement.getState());
                assertContainerOffset(commands, replacement, "+0000");
                ProjectConsoleService console = mock(ProjectConsoleService.class);
                when(console.dockerEnvironment(1L)).thenReturn(java.util.Collections.singletonMap("TZ", "Asia/Tokyo"));
                ReflectionTestUtils.setField(real, "console", console);
                assertContainerOffset(commands, real.restartConfigured(1L), "+0900");
                config.setCommand(commandPrefix + " --env-file user.env --env TZ=UTC" + commandSuffix);
                assertContainerOffset(commands, real.restartConfigured(1L), "+0000");
                assertEquals("STOPPED", real.stop(1L).getState());
            });
        } finally {
            Process cleanup = new ProcessBuilder("docker", "container", "rm", "-f", name).start();
            cleanup.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    private void assertContainerOffset(RuntimeCommandRunner commands, ProjectRuntimeStatus status, String expected) {
        RuntimeCommandRunner.Result timezone = commands.run(
                Arrays.asList("docker", "exec", status.getRuntimeId(), "date", "+%z"), null, 10);
        assertEquals(0, timezone.getExitCode(), timezone.getOutput());
        assertEquals(expected, timezone.getOutput().trim());
    }

    private void runWithRealRuntime(java.util.function.BiConsumer<ProjectRuntimeService, RuntimeCommandRunner> exercise) {
        RuntimeCommandRunner commands = new RuntimeCommandRunner();
        ProjectRuntimeService real = new ProjectRuntimeService(configs, new RuntimeNativeAdapter(commands, mapper),
                commands, new RuntimeOutputParser(), mapper, store);
        ReflectionTestUtils.setField(real, "admission", new DeploymentAdmissionService(configs, mock(com.windsoft.shipyard.mapper.DeploymentTaskMapper.class)));
        ReflectionTestUtils.setField(real, "storage", new ProjectResourceStorage(temp.toString()));
        try {
            exercise.accept(real, commands);
        } finally {
            try {
                if (real.status(1L).isCanStop()) real.stop(1L);
            } finally {
                commands.close();
            }
        }
    }

    @Test void rememberedArtifactCanStartAfterContainerRemovalAndIsRecheckedBeforeExecution() throws Exception {
        String id = String.join("", java.util.Collections.nCopies(64, "a"));
        RuntimeNativeAdapter.Identity container = new RuntimeNativeAdapter.Identity(id, "created", "RUNNING", "UNKNOWN");
        when(adapter.container(id)).thenReturn(container);
        service.bind(1L, request("CONTAINER", id));
        config.setCommand("echo launch");
        UploadedFile original = new UploadedFile();
        original.setId(7L);
        original.setName("original.tar");
        DeployHistory current = new DeployHistory();
        current.setFile(original);
        current.setFileId(7L);
        RuntimeArtifactService artifacts = mock(RuntimeArtifactService.class);
        when(artifacts.current(1L)).thenReturn(current);
        when(artifacts.isAvailable(original)).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "runtimeArtifacts", artifacts);
        assertTrue(service.status(1L).isCanRestart());
        doAnswer(call -> {
            when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id, "created", "STOPPED", "UNKNOWN"));
            return null;
        }).when(adapter).controlContainer(id, "created", false);
        service.prepareArtifactLaunch(1L, 7L, true);
        verify(adapter).controlContainer(id, "created", false);
        when(adapter.container(id)).thenReturn(null);
        assertTrue(service.status(1L).isCanStart());
        assertEquals("original.tar", service.status(1L).getArtifactName());
        assertEquals(7L, service.artifactForLaunch(1L, false));
        service.prepareArtifactLaunch(1L, 7L, false);
        assertThrows(ResponseStatusException.class, () -> service.prepareArtifactLaunch(1L, 6L, false));
        assertThrows(ResponseStatusException.class, () -> service.start(1L));
        verify(adapter, never()).controlContainer(anyString(), anyString(), eq(true));
        when(artifacts.isAvailable(original)).thenReturn(false);
        assertFalse(service.status(1L).isCanStart());
        assertThrows(ResponseStatusException.class, () -> service.artifactForLaunch(1L, false));
    }
    @Test void unrecognizedAndAmbiguousOutputDisablePriorBinding() throws Exception {
        bindProcess(); service.capture(1L,"Exit Code: 0"); assertDisabled();
        bindProcess(); service.capture(1L,"PID=111\nPID=222\n"); assertDisabled();
    }
    @Test void failedAutoBindDisablesPriorBinding() throws Exception {
        bindProcess();when(adapter.process("22222")).thenReturn(null);service.capture(1L,"PID=22222\n");assertDisabled();
    }
    @Test void duplicateBindingAcrossProjectsRejected() throws Exception {
        bindProcess();DeployConfig second=new DeployConfig();second.setId(2L);second.setDeployType("BACKEND");when(configs.getConfigById(2L)).thenReturn(Optional.of(second));
        assertThrows(IllegalArgumentException.class,()->service.bind(2L,request("PROCESS","23456")));
    }
    @Test void unbindDoesNotStopAnything() throws Exception {
        bindProcess();service.unbind(1L);assertFalse(service.status(1L).isBound());verify(adapter,never()).stopProcess(anyString(),anyString());
    }
    @Test void refusesFrontendAndSelfManagement() {
        config.setDeployType("FRONTEND");assertThrows(IllegalArgumentException.class,()->service.status(1L));
        config.setDeployType("BACKEND");config.setCode("quick-deploy-platform");assertThrows(IllegalArgumentException.class,()->service.status(1L));
    }
    @Test void healthProbeCannotTargetArbitraryInternalOrExternalServers() {
        ProjectRuntimeBindingRequest request=request("PROCESS","23456");request.setHealthUrl("http://169.254.169.254/latest/meta-data");
        assertThrows(IllegalArgumentException.class,()->service.bind(1L,request));verifyNoInteractions(adapter);
    }
    @Test void corruptStoreFailsClosed() throws Exception {
        when(store.loadBindings()).thenThrow(new IllegalStateException("database unavailable"));service.load();assertThrows(ResponseStatusException.class,()->service.status(1L));
    }
    @Test void uncertainStartCannotBeRepeatedEvenAfterReload() throws Exception {
        when(adapter.process("23456")).thenReturn(process("original"));ProjectRuntimeBindingRequest request=request("PROCESS","23456");request.setStartCommand("echo start");service.bind(1L,request);
        when(adapter.process("23456")).thenReturn(null);when(runner.run(anyList(),any(),eq(45))).thenReturn(new RuntimeCommandRunner.Result(0,"started, but no PID"));
        assertThrows(ResponseStatusException.class,()->service.start(1L));assertFalse(service.status(1L).isCanStart());assertThrows(ResponseStatusException.class,()->service.start(1L));
        verify(runner,times(1)).run(anyList(),any(),eq(45));
        ProjectRuntimeService loaded=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,store);loaded.load();assertFalse(loaded.status(1L).isCanStart());
    }
    @Test void processStartCapturesNewPidAndKeepsSeparateCommand() throws Exception {
        when(adapter.process("23456")).thenReturn(process("original"));ProjectRuntimeBindingRequest request=request("PROCESS","23456");request.setStartCommand("echo start");service.bind(1L,request);
        when(adapter.process("23456")).thenReturn(null);when(adapter.process("34567")).thenReturn(new RuntimeNativeAdapter.Identity("34567","new","RUNNING","UNKNOWN"));
        when(runner.run(anyList(),any(),eq(45))).thenReturn(new RuntimeCommandRunner.Result(0,"SHIPYARD_PID=34567\n"));
        assertEquals("34567",service.start(1L).getRuntimeId());assertEquals("echo start",service.status(1L).getStartCommand());
    }

    @Test void httpProbeDistinguishesTransportFromActuatorHealthAndRejectsRedirect() throws Exception {
        com.sun.net.httpserver.HttpServer server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/up",exchange->{byte[] body="{\"status\":\"UP\"}".getBytes("UTF-8");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();});
        server.createContext("/down",exchange->{byte[] body="{\"status\":\"DOWN\"}".getBytes("UTF-8");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();});
        server.createContext("/redirect",exchange->{exchange.getResponseHeaders().set("Location","/up");exchange.sendResponseHeaders(302,-1);exchange.close();});server.start();
        try {
            when(adapter.process("23456")).thenReturn(process("original"));
            ProjectRuntimeBindingRequest request=request("PROCESS","23456");String base="http://127.0.0.1:"+server.getAddress().getPort();
            request.setHealthUrl(base+"/up");assertEquals("HEALTHY",service.bind(1L,request).getHealth());
            request.setHealthUrl(base+"/down");assertEquals("UNHEALTHY",service.bind(1L,request).getHealth());
            request.setHealthUrl(base+"/redirect");assertEquals("UNHEALTHY",service.bind(1L,request).getHealth());
        } finally { server.stop(0); }
    }
    private void assertDisabled() throws Exception {
        ProjectRuntimeStatus status=service.status(1L);
        assertEquals("DISABLED",status.getState()); assertNull(status.getRuntimeId());
        assertFalse(status.isCanStart()); assertFalse(status.isCanStop());
        assertThrows(ResponseStatusException.class,()->service.start(1L));
        assertThrows(ResponseStatusException.class,()->service.stop(1L));
        verify(adapter,never()).stopProcess(anyString(),anyString());
    }
    @Test void noIdentifierDisablesAcrossReloadAndCanRecoverWithVerifiedBinding() throws Exception {
        bindProcess(); service.capture(1L,null); assertDisabled();
        ProjectRuntimeService loaded=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,store);loaded.load();
        assertEquals("DISABLED",loaded.status(1L).getState());
        assertThrows(ResponseStatusException.class,()->loaded.start(1L));
        assertThrows(ResponseStatusException.class,()->loaded.stop(1L));
        service.capture(1L,"SHIPYARD_PID=23456");assertTrue(service.status(1L).isCanStop());
    }
    @Test void inspectFailureDisablesOldControlsWithoutFailingDeploymentCapture() throws Exception {
        bindProcess();when(adapter.process("22222")).thenThrow(new IllegalStateException("access denied"));
        assertDoesNotThrow(()->service.capture(1L,"PID=22222"));assertDisabled();
    }
    @Test void validNameIsPersistedAsCanonicalContainerId() throws Exception {
        String id=new String(new char[64]).replace('\0','a');
        when(adapter.container("My-App")).thenReturn(new RuntimeNativeAdapter.Identity(id,"created","RUNNING","UNKNOWN"));
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id,"created","RUNNING","UNKNOWN"));
        service.capture(1L,"SHIPYARD_CONTAINER_NAME=My-App");
        assertEquals(id,service.status(1L).getRuntimeId());assertTrue(service.status(1L).isCanStop());
    }
    @Test void restartReusesOwnedStableContainerWhenOutputHasNoMarker() throws Exception {
        config.setCode("omni-knowledge");
        String oldId = String.join("", java.util.Collections.nCopies(64, "a"));
        String newId = String.join("", java.util.Collections.nCopies(64, "b"));
        when(adapter.container("pywork-omni-knowledge"))
                .thenReturn(new RuntimeNativeAdapter.Identity(oldId, oldId + "|created", "RUNNING", "UNKNOWN",
                        "pywork-omni-knowledge", "omni-knowledge"))
                .thenReturn(new RuntimeNativeAdapter.Identity(newId, newId + "|created", "RUNNING", "UNKNOWN",
                        "pywork-omni-knowledge", "omni-knowledge"));
        service.bind(1L, request("CONTAINER", "pywork-omni-knowledge"));

        service.captureAfterRestart(1L, "restart completed");

        assertEquals(newId, service.status(1L).getRuntimeId());
        assertEquals("pywork-omni-knowledge", service.status(1L).getRuntimeReference());
        assertTrue(service.status(1L).isCanStop());
    }
    @Test void persistenceFailureStillDisablesControlsInMemory() throws Exception {
        bindProcess();doThrow(new IllegalStateException("database write failed")).when(store).saveBindings(anyMap());
        assertDoesNotThrow(()->service.capture(1L,null));
        assertThrows(ResponseStatusException.class,()->service.start(1L));
        assertThrows(ResponseStatusException.class,()->service.stop(1L));
        verify(adapter,never()).stopProcess(anyString(),anyString());
    }

    @Test void unidentifiedDeploymentDisablesPreviouslyAvailableProcessRestart() throws Exception {
        when(adapter.process("23456")).thenReturn(process("original"));
        ProjectRuntimeBindingRequest request=request("PROCESS","23456");request.setStartCommand("echo start");service.bind(1L,request);
        when(adapter.process("23456")).thenReturn(null);assertTrue(service.status(1L).isCanStart());
        service.capture(1L,"deployment completed");assertDisabled();verifyNoInteractions(runner);
        assertEquals("echo start",service.status(1L).getStartCommand());
    }
    @Test void unidentifiedDeploymentDisablesPreviouslyBoundContainer() throws Exception {
        String id=new String(new char[64]).replace('\0','b');
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id,"created","RUNNING","HEALTHY"));
        service.bind(1L,request("CONTAINER",id));assertTrue(service.status(1L).isCanStop());
        service.capture(1L,"");assertDisabled();
        verify(adapter,never()).controlContainer(anyString(),anyString(),anyBoolean());
    }

    private RuntimeNativeAdapter.Identity ownedContainer(String id, String project) {
        return new RuntimeNativeAdapter.Identity(id, id + "|created", "RUNNING", "UNKNOWN", "pywork-app", project);
    }
    @Test void stableContainerNameFollowsOwnedRebuildAcrossReload() throws Exception {
        config.setCode("omni-knowledge");
        String a=String.join("",java.util.Collections.nCopies(64,"a"));
        String b=String.join("",java.util.Collections.nCopies(64,"b"));
        when(adapter.container("pywork-app")).thenReturn(ownedContainer(a,"omni-knowledge"));
        service.bind(1L,request("CONTAINER","pywork-app"));
        assertEquals("pywork-app",store.loadBindings().get("1").getRuntimeId());
        when(adapter.container("pywork-app")).thenReturn(ownedContainer(b,"omni-knowledge"));
        ProjectRuntimeStatus result=service.status(1L);
        assertEquals(b,result.getRuntimeId());assertEquals("pywork-app",result.getRuntimeReference());
        assertTrue(result.isCanStop());
        ProjectRuntimeService loaded=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,store);loaded.load();
        assertEquals(b,loaded.status(1L).getRuntimeId());
        when(adapter.container(b)).thenReturn(ownedContainer(b,"omni-knowledge"));
        loaded.stop(1L);verify(adapter).controlContainer(b,b+"|created",false);
    }
    @Test void sameNameWithWrongOrMissingProjectOwnershipCannotBeTakenOver() throws Exception {
        config.setCode("omni-knowledge");
        String a=String.join("",java.util.Collections.nCopies(64,"a"));
        String b=String.join("",java.util.Collections.nCopies(64,"b"));
        when(adapter.container("pywork-app")).thenReturn(ownedContainer(a,"omni-knowledge"));
        service.bind(1L,request("CONTAINER","pywork-app"));
        for(String owner:new String[]{"other-project",""}) {
            when(adapter.container("pywork-app")).thenReturn(ownedContainer(b,owner));
            assertEquals("IDENTITY_MISMATCH",service.status(1L).getState());
            assertThrows(ResponseStatusException.class,()->service.stop(1L));
        }
        verify(adapter,never()).controlContainer(anyString(),anyString(),anyBoolean());
    }
    @Test void resolvableLegacyIdMigratesToNameWithoutDatabaseSchemaChange() throws Exception {
        String a=String.join("",java.util.Collections.nCopies(64,"a"));
        when(adapter.container(a)).thenReturn(new RuntimeNativeAdapter.Identity(a,a+"|created","RUNNING","UNKNOWN"));
        service.bind(1L,request("CONTAINER",a));
        when(adapter.container(a)).thenReturn(ownedContainer(a,"omni-knowledge"));
        when(adapter.container("pywork-app")).thenReturn(ownedContainer(a,"omni-knowledge"));
        assertEquals(a,service.status(1L).getRuntimeId());
        assertEquals("pywork-app",store.loadBindings().get("1").getRuntimeId());
        assertEquals("pywork-app",service.status(1L).getRuntimeReference());
    }
    @Test void healthCanBeSavedBeforeDeploymentAndSurvivesAutomaticCaptureAndUnlink() throws Exception {
        String url="http://127.0.0.1:1/ready";
        ProjectRuntimeStatus initial=service.configureHealth(1L,url);
        assertEquals("UNBOUND",initial.getState());assertEquals(url,initial.getHealthUrl());
        assertFalse(initial.isCanStop());assertFalse(initial.isCanStart());verifyNoInteractions(adapter,runner);
        when(adapter.process("23456")).thenReturn(process("original"));
        service.capture(1L,"SHIPYARD_PID=23456");assertEquals(url,service.status(1L).getHealthUrl());
        service.unbind(1L);assertEquals(url,service.status(1L).getHealthUrl());
        service.capture(1L,"SHIPYARD_PID=23456");assertEquals(url,service.status(1L).getHealthUrl());
    }
    @Test void healthSettingsNeverRebindIdentityOrExecuteControlCommands() throws Exception {
        bindProcess();service.configureHealth(1L,"http://127.0.0.1:1/ready");
        assertEquals("23456",store.loadBindings().get("1").getRuntimeId());
        assertEquals("original",store.loadBindings().get("1").getFingerprint());
        verify(adapter,never()).stopProcess(anyString(),anyString());
        verify(adapter,never()).controlContainer(anyString(),anyString(),anyBoolean());verifyNoInteractions(runner);
        service.configureHealth(1L,"");assertEquals("",service.status(1L).getHealthUrl());
    }
    @Test void independentHealthConfigurationRejectsRemoteHosts() {
        assertThrows(IllegalArgumentException.class,()->service.configureHealth(1L,"http://10.1.51.132:18120/ready"));
        verify(store,never()).saveBindings(anyMap());
    }
    @Test void stableNameAndFullIdCannotBeAssignedToDifferentProjects() throws Exception {
        String a=String.join("",java.util.Collections.nCopies(64,"a"));
        when(adapter.container("pywork-app")).thenReturn(ownedContainer(a,"omni-knowledge"));
        when(adapter.container(a)).thenReturn(ownedContainer(a,"omni-knowledge"));
        service.bind(1L,request("CONTAINER","pywork-app"));
        DeployConfig second=new DeployConfig();second.setId(2L);second.setDeployType("BACKEND");
        when(configs.getConfigById(2L)).thenReturn(Optional.of(second));
        assertThrows(IllegalArgumentException.class,()->service.bind(2L,request("CONTAINER",a)));
    }


    @Test void boundFileLogHasPriorityAndDoesNotTouchContainer() {
        com.windsoft.shipyard.service.ProjectConsoleService console = mock(com.windsoft.shipyard.service.ProjectConsoleService.class);
        com.windsoft.shipyard.service.FileManagerService files = mock(com.windsoft.shipyard.service.FileManagerService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "console", console);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "fileManager", files);
        when(console.logFile(1L)).thenReturn("/srv/service.log");
        com.windsoft.shipyard.dto.LogTailSnapshot snapshot = new com.windsoft.shipyard.dto.LogTailSnapshot("service.log", "/srv/service.log", "FILE", "ready", false, 1);
        when(files.tail("/srv/service.log")).thenReturn(snapshot);
        assertSame(snapshot, service.logs(1L));
        verifyNoInteractions(adapter);
    }

    @Test void unboundFileFallsBackToVerifiedStoppedContainerLogs() throws Exception {
        String id = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id, "created", "STOPPED", "UNKNOWN"));
        service.bind(1L, request("CONTAINER", id));
        when(adapter.logs(id, "created")).thenReturn("stopped output\n");
        com.windsoft.shipyard.dto.LogTailSnapshot snapshot = service.logs(1L);
        assertEquals("CONTAINER", snapshot.getSource()); assertEquals("stopped output\n", snapshot.getContent());
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id, "replaced", "RUNNING", "UNKNOWN"));
        assertThrows(ResponseStatusException.class, () -> service.logs(1L));
        verify(adapter, times(1)).logs(id, "created");
    }

    @Test void processWithoutFileCannotReadAnotherLogSource() throws Exception {
        bindProcess();
        assertThrows(ResponseStatusException.class, () -> service.logs(1L));
        verify(adapter, never()).logs(anyString(), anyString());
    }

    private com.windsoft.shipyard.dto.ProjectLogQuery timeQuery() {
        com.windsoft.shipyard.dto.ProjectLogQuery q = new com.windsoft.shipyard.dto.ProjectLogQuery();
        q.setSince("2026-11-19T10:00:00+08:00");q.setUntil("2026-11-19T11:00:00+08:00");return q;
    }
    @Test void timeQueryReadsConfiguredFileWithoutInspectingOrControllingRuntime() throws Exception {
        com.windsoft.shipyard.service.ProjectConsoleService console=mock(com.windsoft.shipyard.service.ProjectConsoleService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"console",console);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"logReader",new com.windsoft.shipyard.service.ProjectLogReader());
        Path file=Files.write(temp.resolve("runtime.log"),"2026-11-19 10:00:00 ERROR evidence\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(console.logFile(1L)).thenReturn(file.toString());
        assertEquals(1,service.queryLogs(1L,timeQuery()).getLines().size());verifyNoInteractions(adapter,runner);
    }
    @Test void timeQueryReadsOnlyVerifiedContainerAndRejectsReplacedIdentity() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(service,"logReader",new com.windsoft.shipyard.service.ProjectLogReader());
        String id=String.join("",java.util.Collections.nCopies(64,"a"));
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id,"created","STOPPED","UNKNOWN"));
        service.bind(1L,request("CONTAINER",id));
        when(adapter.logs(eq(id),eq("created"),anyString(),anyString())).thenReturn("2026-11-19T02:00:00Z ERROR evidence\n");
        assertEquals("CONTAINER",service.queryLogs(1L,timeQuery()).getSource());
        when(adapter.container(id)).thenReturn(new RuntimeNativeAdapter.Identity(id,"reused","RUNNING","UNKNOWN"));
        assertThrows(ResponseStatusException.class,()->service.queryLogs(1L,timeQuery()));
        verify(adapter,times(1)).logs(eq(id),eq("created"),anyString(),anyString());verifyNoInteractions(runner);
    }
}
