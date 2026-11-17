package com.windsoft.shipyard.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectRuntimeBindingRequest;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import com.windsoft.shipyard.service.RuntimeCommandRunner;
import com.windsoft.shipyard.service.RuntimeNativeAdapter;
import com.windsoft.shipyard.service.RuntimeOutputParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import java.nio.file.Files;
import java.nio.file.Path;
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
    private DeployConfig config;
    private ObjectMapper mapper;

    @BeforeEach
    void setup() {
        configs=mock(DeployConfigService.class);adapter=mock(RuntimeNativeAdapter.class);runner=mock(RuntimeCommandRunner.class);mapper=new ObjectMapper();
        config=new DeployConfig();config.setId(1L);config.setDeployType("BACKEND");config.setCommandExecutor("AUTO");
        when(configs.getConfigById(1L)).thenReturn(Optional.of(config));
        service=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,temp.resolve("runtime.json").toString());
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
        bindProcess();ProjectRuntimeService loaded=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,temp.resolve("runtime.json").toString());loaded.load();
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
        Files.write(temp.resolve("runtime.json"),"{broken".getBytes("UTF-8"));service.load();assertThrows(ResponseStatusException.class,()->service.status(1L));
    }
    @Test void uncertainStartCannotBeRepeatedEvenAfterReload() throws Exception {
        when(adapter.process("23456")).thenReturn(process("original"));ProjectRuntimeBindingRequest request=request("PROCESS","23456");request.setStartCommand("echo start");service.bind(1L,request);
        when(adapter.process("23456")).thenReturn(null);when(runner.run(anyList(),any(),eq(45))).thenReturn(new RuntimeCommandRunner.Result(0,"started, but no PID"));
        assertThrows(ResponseStatusException.class,()->service.start(1L));assertFalse(service.status(1L).isCanStart());assertThrows(ResponseStatusException.class,()->service.start(1L));
        verify(runner,times(1)).run(anyList(),any(),eq(45));
        ProjectRuntimeService loaded=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,temp.resolve("runtime.json").toString());loaded.load();assertFalse(loaded.status(1L).isCanStart());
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
        ProjectRuntimeService loaded=new ProjectRuntimeService(configs,adapter,runner,new RuntimeOutputParser(),mapper,temp.resolve("runtime.json").toString());loaded.load();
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
    @Test void persistenceFailureStillDisablesControlsInMemory() throws Exception {
        bindProcess();Path store=temp.resolve("runtime.json");Files.delete(store);Files.createDirectory(store);
        Files.write(store.resolve("blocker"),new byte[]{1});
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

}
