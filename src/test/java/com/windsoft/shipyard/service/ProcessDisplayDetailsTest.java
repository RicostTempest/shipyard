package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.SystemProcess;
import org.junit.jupiter.api.Test;
import oshi.software.os.OSProcess;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 验证应用入口识别、白名单参数、权限降级和进程信息不泄露启动秘密
 */
class ProcessDisplayDetailsTest {
    @Test void identifiesJavaJarAndExportsOnlySafeOptions() throws Exception {
        SystemProcess item = display("java", "java", "-Ddb.password=JVM_SECRET", "-jar", "/apps/orders.jar",
                "--server.port=8088", "--spring.profiles.active", "prod", "--password=CLI_SECRET", "--token", "TOKEN_SECRET");
        assertEquals("orders.jar", item.getApplicationName());
        assertEquals("java -jar orders.jar --server.port=8088 --spring.profiles.active=prod", item.getCommandSummary());
        String json = new ObjectMapper().writeValueAsString(item);
        assertFalse(json.contains("JVM_SECRET")); assertFalse(json.contains("CLI_SECRET")); assertFalse(json.contains("TOKEN_SECRET"));
        assertTrue(ProcessDisplayDetails.matches(item, "orders.jar"));
        assertTrue(ProcessDisplayDetails.matches(item, "/work/orders"));
        assertTrue(ProcessDisplayDetails.matches(item, "8088"));
        assertFalse(ProcessDisplayDetails.matches(item, "cli_secret"));
    }
    @Test void identifiesWindowsJarPaths() {
        SystemProcess item = display("java.exe", "C:\\Java\\java.exe", "-jar", "C:\\Program Files\\Apps\\billing.jar");
        assertEquals("billing.jar", item.getApplicationName());
    }
    @Test void skipsClasspathAndModuleOptionsBeforeJavaMainClass() {
        assertEquals("com.acme.Boot", display("java", "java", "-cp", "/lib/*", "--add-opens", "java.base/java.lang=ALL-UNNAMED", "com.acme.Boot", "not-a-secret-we-show").getApplicationName());
        assertEquals("orders/com.acme.Main", display("java", "java", "-m", "orders/com.acme.Main").getApplicationName());
    }
    @Test void identifiesPythonModulesAndScriptsAndNodeScripts() {
        assertEquals("uvicorn main:app", display("python3.11", "python3.11", "-m", "uvicorn", "main:app", "--port", "18120").getApplicationName());
        SystemProcess python = display("python", "python", "-u", "/apps/worker.py", "--password", "secret");
        assertEquals("worker.py", python.getApplicationName()); assertFalse(python.getCommandSummary().contains("secret"));
        assertEquals("server.mjs", display("node", "node", "--require", "instrumentation.js", "/apps/server.mjs").getApplicationName());
    }
    @Test void neverDisplaysInlineCodeOrArbitraryArguments() {
        assertEquals("python", display("python", "python", "-c", "print('TOP_SECRET')").getCommandSummary());
        assertEquals("node", display("node", "node", "--eval", "process.env.SECRET").getCommandSummary());
        assertEquals("bash", display("bash", "bash", "-c", "echo SECRET").getCommandSummary());
    }
    @Test void unavailableOsInformationDoesNotBreakTheList() {
        OSProcess process = mock(OSProcess.class);
        when(process.getPath()).thenThrow(new IllegalStateException("denied"));
        when(process.getCurrentWorkingDirectory()).thenThrow(new IllegalStateException("denied"));
        when(process.getArguments()).thenThrow(new IllegalStateException("denied"));
        SystemProcess item = new SystemProcess(); item.setName("java");
        ProcessDisplayDetails.enrich(item, process);
        assertEquals("java", item.getApplicationName()); assertEquals("java", item.getCommandSummary());
        assertEquals("", item.getExecutablePath()); assertEquals("", item.getWorkingDirectory());
        doReturn(null).when(process).getArguments(); ProcessDisplayDetails.enrich(item, process);
        assertEquals("java", item.getApplicationName());
    }
    @Test void boundsOutputAndRejectsUnsafeOptionValues() {
        SystemProcess item = display("java", "java", "-jar", "app.jar", "--host=https://user:SECRET@server", "--port=8080", "--spring.application.name=orders");
        assertEquals("java -jar app.jar --port=8080 --spring.application.name=orders", item.getCommandSummary());
        assertFalse(item.getCommandSummary().contains("SECRET"));
        assertEquals("java", display("java", "java", "-jar").getApplicationName());
        assertEquals("java", display("java", "java", "-cp").getApplicationName());
    }
    private static SystemProcess display(String name, String... args) {
        OSProcess process = mock(OSProcess.class);
        when(process.getPath()).thenReturn("/usr/bin/" + name);
        when(process.getCurrentWorkingDirectory()).thenReturn("/work/orders");
        when(process.getArguments()).thenReturn(Arrays.asList(args));
        SystemProcess item = new SystemProcess(); item.setName(name); item.setPid(123); item.setParentPid(1); item.setUser("root");
        ProcessDisplayDetails.enrich(item, process); return item;
    }
}
