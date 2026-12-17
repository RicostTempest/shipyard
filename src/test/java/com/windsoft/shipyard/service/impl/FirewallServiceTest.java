package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.service.FirewallService;
import com.windsoft.shipyard.service.RuntimeCommandRunner;
import com.windsoft.shipyard.dto.FirewallRuleRequest;
import com.windsoft.shipyard.dto.FirewallStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 防火墙写入配置、参数校验与管理端口保护测试，不改真实规则
 */
class FirewallServiceTest {
    private RuntimeCommandRunner runner;
    private FirewallService service;
    @BeforeEach void setup(){runner=mock(RuntimeCommandRunner.class);service=spy(new FirewallService(runner));ReflectionTestUtils.setField(service,"serverPort",8210);}
    @Test
    void writesEnabledByDefaultWithoutApplicationConfig() {
        firewallContext().run(context -> assertEquals(Boolean.TRUE,
                ReflectionTestUtils.getField(context.getBean(FirewallService.class), "writeEnabled")));
    }

    @Test
    void applicationConfigEnablesWritesUnlessExplicitlyDisabled() throws IOException {
        PropertySource<?> application = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml")).get(0);
        ApplicationContextRunner configured = firewallContext().withInitializer(context ->
                context.getEnvironment().getPropertySources().addLast(application));
        configured.run(context -> assertEquals(Boolean.TRUE,
                ReflectionTestUtils.getField(context.getBean(FirewallService.class), "writeEnabled")));
        configured.withPropertyValues("QUICK_DEPLOY_FIREWALL_WRITE_ENABLED=false").run(context -> {
            FirewallService firewall = context.getBean(FirewallService.class);
            ResponseStatusException rejected = assertThrows(ResponseStatusException.class, () -> firewall.add(request()));
            assertEquals(HttpStatus.FORBIDDEN, rejected.getStatus());
            verify(runner, never()).run(anyList(), any(), anyInt());
        });
    }

    private ApplicationContextRunner firewallContext() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(PropertyPlaceholderAutoConfiguration.class))
                .withInitializer(context -> {
                    context.getEnvironment().getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    context.getEnvironment().getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withBean(RuntimeCommandRunner.class, () -> runner)
                .withUserConfiguration(FirewallService.class);
    }
    @Test void managementAndSshPortsCannotBeDenied(){writable();FirewallRuleRequest request=request();request.setAction("deny");request.setPort(8210);assertThrows(IllegalArgumentException.class,()->service.add(request));request.setPort(22);assertThrows(IllegalArgumentException.class,()->service.add(request));verifyNoInteractions(runner);}
    @Test void sourcesCannotContainCommandsOrHostnames(){writable();FirewallRuleRequest request=request();request.setSource("127.0.0.1;touch /tmp/injected");assertThrows(IllegalArgumentException.class,()->service.add(request));request.setSource("example.com");assertThrows(IllegalArgumentException.class,()->service.add(request));request.setSource("10.0.0.1/99");assertThrows(IllegalArgumentException.class,()->service.add(request));verifyNoInteractions(runner);}
    @Test void nonPlatformRulesCannotBeDeleted(){writable();assertThrows(IllegalArgumentException.class,()->service.delete("external"));verifyNoInteractions(runner);}
    @Test void wildcardRulesAreDeletedByFullSpecificationNotRuleNumber() {
        writable();
        FirewallStatus before = service.status();
        FirewallStatus.Rule rule = new FirewallStatus.Rule(); rule.setId("wildcard-rule");
        rule.setManaged(true); rule.setDescription("[ 7] 18183/tcp (v6)             ALLOW IN    Anywhere (v6)              # shipyard-managed");
        before.getRules().add(rule);
        FirewallStatus after = new FirewallStatus(); after.setState("ACTIVE");
        doReturn(before, after).when(service).status();
        when(runner.run(anyList(), isNull(), anyInt())).thenReturn(new RuntimeCommandRunner.Result(0, "deleted"));
        service.delete("wildcard-rule");
        verify(runner).run(argThat(args -> args.contains("::/0") && args.contains("18183") && !args.contains("7")), isNull(), anyInt());
    }
    private void writable(){ReflectionTestUtils.setField(service,"writeEnabled",true);FirewallStatus status=new FirewallStatus();status.setBackend("ufw");status.setState("ACTIVE");status.setWritable(true);doReturn(status).when(service).status();}
    private FirewallRuleRequest request(){FirewallRuleRequest request=new FirewallRuleRequest();request.setAction("allow");request.setPort(8080);request.setProtocol("tcp");request.setSource("10.0.0.0/24");request.setConfirmed(true);return request;}
}
