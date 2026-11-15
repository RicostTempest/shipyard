package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.service.frontend.FrontendArchiveValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xiesong
 * @date 2026-07-26
 * @description 部署配置编码解析与数字ID降级策略测试
 */
class DeployConfigServiceImplTest {

    private DeployConfigMapper deployConfigMapper;
    private DeployConfigServiceImpl service;

    @BeforeEach
    void setUp() {
        deployConfigMapper = mock(DeployConfigMapper.class);
        service = new DeployConfigServiceImpl(mock(FrontendArchiveValidator.class));
        ReflectionTestUtils.setField(service, "baseMapper", deployConfigMapper);
    }

    @Test
    void codeMatchHasPriorityOverIdFallback() {
        DeployConfig codedConfig = config(42L, "admin-12");
        when(deployConfigMapper.selectOne(any())).thenReturn(codedConfig);

        Optional<DeployConfig> resolved = service.resolveConfigReference("admin-12");

        assertEquals(42L, resolved.map(DeployConfig::getId).orElse(null));
    }

    @Test
    void numericReferenceFallsBackToIdWhenCodeIsMissing() {
        DeployConfig legacyConfig = config(12L, null);
        when(deployConfigMapper.selectOne(any())).thenReturn(null);
        when(deployConfigMapper.selectById(12L)).thenReturn(legacyConfig);

        Optional<DeployConfig> resolved = service.resolveConfigReference("12");

        assertEquals(12L, resolved.map(DeployConfig::getId).orElse(null));
    }

    @Test
    void nonNumericReferenceDoesNotFallBackToId() {
        when(deployConfigMapper.selectOne(any())).thenReturn(null);

        assertEquals(Optional.empty(), service.resolveConfigReference("admin-web"));
    }

    @Test
    void rejectsMissingNumericAndWhitespaceCodesWhenSaving() {
        assertThrows(IllegalArgumentException.class, () -> service.saveConfig(validConfig(null)));
        assertThrows(IllegalArgumentException.class, () -> service.saveConfig(validConfig("12345")));
        assertThrows(IllegalArgumentException.class, () -> service.saveConfig(validConfig("admin web")));
        assertThrows(IllegalArgumentException.class, () -> service.saveConfig(validConfig(" admin-web")));
    }

    private DeployConfig validConfig(String code) {
        DeployConfig config = config(null, code);
        config.setName("Admin Web");
        config.setFilePattern(".*\\.jar");
        config.setCommand("java -jar app.jar");
        config.setDeployPath("/srv/admin-web");
        config.setCommandExecutor("AUTO");
        config.setDeployType("BACKEND");
        return config;
    }

    private DeployConfig config(Long id, String code) {
        DeployConfig config = new DeployConfig();
        config.setId(id);
        config.setCode(code);
        return config;
    }
}
