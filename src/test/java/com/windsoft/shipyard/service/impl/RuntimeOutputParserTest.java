package com.windsoft.shipyard.service.impl;
import com.windsoft.shipyard.service.RuntimeOutputParser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 启动脚本输出识别与歧义防护测试
 */
class RuntimeOutputParserTest {
    private final RuntimeOutputParser parser=new RuntimeOutputParser();
    @Test void recognizesExplicitPidAndChineseMarkers() {
        assertEquals("PROCESS:12345",parser.parse("started\n SHIPYARD_PID=12345 \nExit Code: 0"));
        assertEquals("PROCESS:12345",parser.parse("进程ID：12345"));
        assertEquals("PROCESS:12345",parser.parse("PID:12345"));
    }
    @Test void recognizesDockerOutputAndExplicitContainerMarker() {
        String id="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        assertEquals("CONTAINER:"+id,parser.parse(id+"\nExit Code: 0"));
        assertEquals("CONTAINER:abcdef123456",parser.parse("CONTAINER_ID=abcdef123456"));
    }
    @Test void rejectsArbitraryNumbersInjectionAndMultipleInstances() {
        assertNull(parser.parse("2026-11-17 12345 started"));assertNull(parser.parse("PID=123; kill -9 1"));
        assertNull(parser.parse("PID=123\nPID=456"));assertNull(parser.parse("PID=123\nCONTAINER_ID=abcdef123456"));
        assertNull(parser.parse("12345"));assertNull(parser.parse("PID=0"));
    }
    @Test void duplicateSameMarkerIsNotAmbiguous() { assertEquals("PROCESS:12345",parser.parse("PID=12345\nPID=12345")); }
    @Test void explicitContainerNamesPreserveCaseAndRejectAmbiguityOrInjection() {
        assertEquals("CONTAINER:My-App",parser.parse("SHIPYARD_CONTAINER_NAME=My-App"));
        assertEquals("CONTAINER:app_1",parser.parse("容器名称：app_1"));
        assertNull(parser.parse("CONTAINER_NAME=--help"));
        assertNull(parser.parse("CONTAINER_NAME=app;whoami"));
        assertNull(parser.parse("CONTAINER_NAME=app\nPID=12345"));
        assertNull(parser.parse("CONTAINER_NAME=app\nCONTAINER_NAME=other"));
    }

}
