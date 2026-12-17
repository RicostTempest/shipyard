package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.service.*;
import com.windsoft.shipyard.dto.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.http.MediaType;
import java.util.Collections;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 系统监控响应、鉴权、参数与危险操作确认测试
 */
class SystemControllerTest {
    private MockMvc mvc;
    private HostMonitorService monitor;
    private SystemProcessService processes;
    private FirewallService firewall;
    private SystemAccessService access;
    @BeforeEach void setup() {
        monitor=mock(HostMonitorService.class); processes=mock(SystemProcessService.class);firewall=mock(FirewallService.class);
        access=new SystemAccessService();ReflectionTestUtils.setField(access,"token","system-test");
        mvc=MockMvcBuilders.standaloneSetup(new SystemController(monitor,access,processes,firewall)).setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test void overviewAndHistoryUseTypedEnvelope() throws Exception {
        HostMetrics sample=new HostMetrics();sample.setCpuPercent(null);sample.setMemoryTotal(1000);sample.setMemoryUsed(500);
        when(monitor.current()).thenReturn(sample);when(monitor.history()).thenReturn(Collections.singletonList(sample));
        mvc.perform(get("/api/v2/system/overview")).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.memoryTotal").value(1000));
        mvc.perform(get("/api/v2/system/metrics")).andExpect(status().isOk()).andExpect(jsonPath("$.data[0].memoryUsed").value(500));
    }
    @Test void secretsRequiredBeforeSensitiveReads() throws Exception {
        mvc.perform(get("/api/v2/system/processes")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        mvc.perform(get("/api/v2/system/firewall").header("X-System-Token","wrong")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v2/system/disks")).andExpect(status().isUnauthorized());
        verifyNoInteractions(processes,firewall);
    }
    @Test void absentConfiguredTokenFailsClosed() throws Exception {
        ReflectionTestUtils.setField(access,"token","");mvc.perform(get("/api/v2/system/processes").header("X-System-Token","anything")).andExpect(status().isServiceUnavailable());verifyNoInteractions(processes);
    }
    @Test void validCredentialsAllowProcessListing() throws Exception {
        when(processes.list("","memory")).thenReturn(Collections.emptyList());mvc.perform(get("/api/v2/system/processes").header("X-System-Token","system-test")).andExpect(status().isOk()).andExpect(jsonPath("$.data").isArray());
    }
    @Test void processMetadataKeepsTypedResponseAndSupportsApplicationSearch() throws Exception {
        SystemProcess sample = new SystemProcess(); sample.setName("java"); sample.setPid(123);
        sample.setApplicationName("orders.jar"); sample.setCommandSummary("java -jar orders.jar --server.port=8088");
        sample.setExecutablePath("/usr/bin/java"); sample.setWorkingDirectory("/apps/orders");
        when(processes.list("orders", "memory")).thenReturn(Collections.singletonList(sample));
        mvc.perform(get("/api/v2/system/processes").param("search", "orders").header("X-System-Token", "system-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].applicationName").value("orders.jar"))
                .andExpect(jsonPath("$.data[0].commandSummary").value("java -jar orders.jar --server.port=8088"))
                .andExpect(jsonPath("$.data[0].workingDirectory").value("/apps/orders"))
                .andExpect(jsonPath("$.data[0].commandLine").doesNotExist());
    }
    @Test void diskSnapshotRequiresTokenAndUsesMonitorCache() throws Exception {
        HostMetrics sample = new HostMetrics();
        HostMetrics.Disk disk = new HostMetrics.Disk(); disk.setMount("/data"); disk.setAvailable(2048); disk.setTotal(4096);
        sample.setDisks(Collections.singletonList(disk)); when(monitor.current()).thenReturn(sample);
        mvc.perform(get("/api/v2/system/disks").header("X-System-Token","system-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.disks[0].mount").value("/data"))
                .andExpect(jsonPath("$.data.disks[0].available").value(2048));
        verify(monitor).current(); verify(monitor, never()).sample();
    }
    @Test void stoppingRequiresConfirmationAndIdentity() throws Exception {
        mvc.perform(post("/api/v2/system/processes/stop").header("X-System-Token","system-test").contentType(MediaType.APPLICATION_JSON).content("{\"pid\":123,\"identity\":\"123:1\",\"confirmed\":false}")).andExpect(status().isBadRequest());verifyNoInteractions(processes);
    }
    @Test void firewallRejectsInvalidPortAndMissingDeleteConfirmation() throws Exception {
        mvc.perform(post("/api/v2/system/firewall/rules").header("X-System-Token","system-test").contentType(MediaType.APPLICATION_JSON).content("{\"port\":70000,\"protocol\":\"tcp\",\"action\":\"allow\",\"source\":\"0.0.0.0/0\",\"confirmed\":true}")).andExpect(status().isBadRequest());
        mvc.perform(delete("/api/v2/system/firewall/rules/example").header("X-System-Token","system-test")).andExpect(status().isBadRequest());verifyNoInteractions(firewall);
    }
}
