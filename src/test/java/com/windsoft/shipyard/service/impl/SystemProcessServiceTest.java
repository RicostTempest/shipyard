package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.service.SystemProcessService;
import com.windsoft.shipyard.service.RuntimeNativeAdapter;
import com.windsoft.shipyard.dto.ProcessStopRequest;
import org.junit.jupiter.api.Test;
import java.lang.management.ManagementFactory;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 禁止停止自身及初始系统进程，不执行真实终止
 */
class SystemProcessServiceTest {
    @Test void selfAndSystemCannotBeStopped(){RuntimeNativeAdapter adapter=mock(RuntimeNativeAdapter.class);SystemProcessService service=new SystemProcessService(adapter);ProcessStopRequest request=new ProcessStopRequest();request.setConfirmed(true);request.setIdentity("invalid");request.setPid(Integer.parseInt(ManagementFactory.getRuntimeMXBean().getName().split("@")[0]));assertThrows(IllegalArgumentException.class,()->service.stop(request));request.setPid(4);assertThrows(IllegalArgumentException.class,()->service.stop(request));request.setPid(1);assertThrows(IllegalArgumentException.class,()->service.stop(request));verifyNoInteractions(adapter);}
    @Test void listsCurrentHostProcessWithSafeIdentification() {
        SystemProcessService service = new SystemProcessService(mock(RuntimeNativeAdapter.class));
        int pid = Integer.parseInt(ManagementFactory.getRuntimeMXBean().getName().split("@")[0]);
        com.windsoft.shipyard.dto.SystemProcess current = service.list(String.valueOf(pid), "pid").stream()
                .filter(item -> item.getPid() == pid).findFirst().orElseThrow(() -> new AssertionError("Current process missing"));
        assertNotNull(current.getApplicationName()); assertFalse(current.getApplicationName().isEmpty());
        assertNotNull(current.getCommandSummary()); assertTrue(current.isProtectedProcess());
    }
    @Test void confirmationCannotBeBypassed(){RuntimeNativeAdapter adapter=mock(RuntimeNativeAdapter.class);SystemProcessService service=new SystemProcessService(adapter);assertThrows(IllegalArgumentException.class,()->service.stop(new ProcessStopRequest()));verifyNoInteractions(adapter);}
}
