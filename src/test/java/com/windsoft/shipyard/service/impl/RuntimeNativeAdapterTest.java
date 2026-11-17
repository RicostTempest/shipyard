package com.windsoft.shipyard.service.impl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.service.RuntimeCommandRunner;
import com.windsoft.shipyard.service.RuntimeNativeAdapter;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 原生适配器参数注入防护与容器 CLI 身份校验测试
 */
class RuntimeNativeAdapterTest {
    @Test void rejectsShellInjectionBeforeExecutingAnything() {
        RuntimeCommandRunner runner=mock(RuntimeCommandRunner.class);RuntimeNativeAdapter adapter=new RuntimeNativeAdapter(runner,new ObjectMapper());
        assertThrows(IllegalArgumentException.class,()->adapter.process("123;whoami"));
        assertThrows(IllegalArgumentException.class,()->adapter.process("1"));
        assertThrows(IllegalArgumentException.class,()->adapter.container("--help"));verifyNoInteractions(runner);
    }
    @Test void parsesDockerStateHealthAndFullIdentity() throws Exception {
        RuntimeCommandRunner runner=mock(RuntimeCommandRunner.class);String id="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        when(runner.run(anyList(),isNull(),eq(6))).thenReturn(new RuntimeCommandRunner.Result(0,"[{\"Id\":\""+id+"\",\"Created\":\"created\",\"State\":{\"Running\":true,\"Status\":\"running\",\"Health\":{\"Status\":\"healthy\"}}}]"));
        RuntimeNativeAdapter.Identity result=new RuntimeNativeAdapter(runner,new ObjectMapper()).container("aaaaaaaaaaaa");
        assertEquals(id,result.getId());assertEquals("RUNNING",result.getState());assertEquals("HEALTHY",result.getHealth());
    }
    @Test void cannotControlReplacedContainer() throws Exception {
        RuntimeCommandRunner runner=mock(RuntimeCommandRunner.class);String id="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        when(runner.run(anyList(),isNull(),eq(6))).thenReturn(new RuntimeCommandRunner.Result(0,"[{\"Id\":\""+id+"\",\"Created\":\"new\",\"State\":{\"Running\":false,\"Status\":\"exited\"}}]"));
        RuntimeNativeAdapter adapter=new RuntimeNativeAdapter(runner,new ObjectMapper());
        assertThrows(IllegalArgumentException.class,()->adapter.controlContainer(id,"old",false));verify(runner,never()).run(anyList(),any(),eq(20));
    }
    @Test void containerNameMustMatchExactlyAndResolvesToFullId() throws Exception {
        RuntimeCommandRunner runner=mock(RuntimeCommandRunner.class);String id=new String(new char[64]).replace('\0','a');
        when(runner.run(anyList(),isNull(),eq(6))).thenReturn(new RuntimeCommandRunner.Result(0,"[{\"Id\":\""+id+"\",\"Name\":\"/My-App\",\"Created\":\"created\",\"State\":{\"Running\":true}}]"));
        RuntimeNativeAdapter adapter=new RuntimeNativeAdapter(runner,new ObjectMapper());
        assertEquals(id,adapter.container("My-App").getId());
        assertThrows(IllegalStateException.class,()->adapter.container("my-app"));
    }

}
