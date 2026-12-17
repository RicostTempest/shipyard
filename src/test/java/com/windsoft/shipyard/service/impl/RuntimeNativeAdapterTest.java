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
    @Test void distinguishesMissingContainerFromUnavailableDockerDaemon() throws Exception {
        RuntimeCommandRunner runner = mock(RuntimeCommandRunner.class);
        when(runner.run(anyList(), isNull(), eq(6)))
                .thenReturn(new RuntimeCommandRunner.Result(1, "[]\nError: No such container: pywork-app"))
                .thenReturn(new RuntimeCommandRunner.Result(1, "Cannot connect to the Docker daemon"));
        RuntimeNativeAdapter adapter = new RuntimeNativeAdapter(runner, new ObjectMapper());
        assertNull(adapter.container("pywork-app"));
        assertThrows(IllegalStateException.class, () -> adapter.container("pywork-app"));
    }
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

    @Test void readsStableNameAndManagedProjectFromDockerInspect() throws Exception {
        RuntimeCommandRunner runner=mock(RuntimeCommandRunner.class);
        String id=String.join("",java.util.Collections.nCopies(64,"a"));
        String output="[{\"Id\":\""+id+"\",\"Name\":\"/pywork-app\",\"Created\":\"created\",\"State\":{\"Running\":true},\"Config\":{\"Labels\":{\"io.pywork.managed\":\"1\",\"io.pywork.project\":\"omni-knowledge\"}}}]";
        when(runner.run(anyList(),isNull(),eq(6))).thenReturn(new RuntimeCommandRunner.Result(0,output));
        RuntimeNativeAdapter.Identity result=new RuntimeNativeAdapter(runner,new ObjectMapper()).container("pywork-app");
        assertEquals("pywork-app",result.getContainerName());assertEquals("omni-knowledge",result.getManagedProject());
    }


    @Test void readsContainerLogsWithFixedArgumentsAndRevalidatesIdentity() throws Exception {
        RuntimeCommandRunner runner = mock(RuntimeCommandRunner.class);
        String id = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        when(runner.run(eq(java.util.Arrays.asList("docker", "container", "inspect", id)), isNull(), eq(6)))
                .thenReturn(new RuntimeCommandRunner.Result(0, "[{\"Id\":\"" + id + "\",\"Created\":\"created\",\"State\":{\"Running\":true}}]"));
        when(runner.run(eq(java.util.Arrays.asList("docker", "logs", "--tail", "100", "--timestamps", id)), isNull(), eq(6)))
                .thenReturn(new RuntimeCommandRunner.Result(0, "ready\n"));
        RuntimeNativeAdapter adapter = new RuntimeNativeAdapter(runner, new ObjectMapper());
        assertEquals("ready\n", adapter.logs(id, id + "|created"));
        assertThrows(IllegalArgumentException.class, () -> adapter.logs(id, "replaced"));
        verify(runner, times(1)).run(eq(java.util.Arrays.asList("docker", "logs", "--tail", "100", "--timestamps", id)), isNull(), eq(6));
    }

    @Test void timeWindowUsesFixedDockerArgumentsAndUtcInstants() throws Exception {
        RuntimeCommandRunner runner=mock(RuntimeCommandRunner.class);String id=String.join("",java.util.Collections.nCopies(64,"a"));
        when(runner.run(eq(java.util.Arrays.asList("docker","container","inspect",id)),isNull(),eq(6)))
            .thenReturn(new RuntimeCommandRunner.Result(0,"[{\"Id\":\""+id+"\",\"Created\":\"created\",\"State\":{\"Running\":false,\"Status\":\"exited\"}}]"));
        java.util.List<String> args=java.util.Arrays.asList("docker","logs","--timestamps","--since","2026-11-19T02:00:00Z","--until","2026-11-19T03:00:00Z",id);
        when(runner.run(eq(args),isNull(),eq(6))).thenReturn(new RuntimeCommandRunner.Result(0,"log-output"));
        RuntimeNativeAdapter adapter=new RuntimeNativeAdapter(runner,new ObjectMapper());
        assertEquals("log-output",adapter.logs(id,id+"|created","2026-11-19T10:00:00+08:00","2026-11-19T11:00:00+08:00"));
        verify(runner).run(eq(args),isNull(),eq(6));
        assertThrows(IllegalArgumentException.class,()->adapter.logs(id,"replaced","2026-11-19T10:00:00+08:00","2026-11-19T11:00:00+08:00"));
        verify(runner,times(1)).run(eq(args),isNull(),eq(6));
    }
}
