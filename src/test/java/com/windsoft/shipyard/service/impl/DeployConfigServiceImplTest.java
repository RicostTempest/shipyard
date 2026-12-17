package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.frontend.FrontendArchiveValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    private com.windsoft.shipyard.service.ProjectConsoleService projectConsole;

    @BeforeEach
    void setUp() {
        deployConfigMapper = mock(DeployConfigMapper.class);
        projectConsole = mock(com.windsoft.shipyard.service.ProjectConsoleService.class);
        service = new DeployConfigServiceImpl(mock(FrontendArchiveValidator.class), mock(com.windsoft.shipyard.service.ProjectSqlScriptRecordService.class), mock(com.windsoft.shipyard.service.ProjectReleaseRecordService.class), projectConsole, mock(com.windsoft.shipyard.mapper.DeploymentProjectMemberMapper.class), mock(com.windsoft.shipyard.service.ServiceSqlSchemaBindingRecordService.class));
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

    @Test
    void invalidScriptDeploymentPathIsRejectedBeforeWritingProject() {
        DeployConfig config = validConfig("example");
        config.setId(7L);
        org.mockito.Mockito.doThrow(new IllegalArgumentException("服务部署目标须设为所选工作目录的 sources 子目录"))
                .when(projectConsole).validateConfiguration(config);

        assertThrows(IllegalArgumentException.class, () -> service.saveConfig(config));
        org.mockito.Mockito.verify(deployConfigMapper, org.mockito.Mockito.never()).updateById(any());
        org.mockito.Mockito.verify(deployConfigMapper, org.mockito.Mockito.never()).insert(any());
    }

    @Test
    void unboundPythonServiceDoesNotClaimAnotherServicesArtifact() {
        DeployConfig omniKnowledge = releaseConfig(1L, "omni-knowledge", "PYTHON_SCRIPT",
                DeployConfigService.UNBOUND_PYTHON_PATTERN);
        when(deployConfigMapper.selectList(any())).thenReturn(Collections.singletonList(omniKnowledge));

        assertNull(service.findMatchingConfig("agent-workflow.tar"));
    }

    @Test
    void exactArtifactBindingWinsOverCompatibleRuleAndDoesNotTreatNameAsRegex() {
        DeployConfig omniKnowledge = releaseConfig(1L, "omni-knowledge", "PYTHON_SCRIPT",
                DeployConfigService.UNBOUND_PYTHON_PATTERN);
        String fileName = "agent-workflow+release.tar";
        DeployConfig lgh = releaseConfig(2L, "agent-workflow", "PYTHON_SCRIPT",
                "^" + Pattern.quote(fileName) + "$");
        DeployConfig legacy = releaseConfig(3L, "legacy", "BACKEND", "agent-workflow.*");
        when(deployConfigMapper.selectList(any())).thenReturn(Arrays.asList(omniKnowledge, legacy, lgh));

        assertEquals(lgh, service.findMatchingConfig(fileName));
        assertEquals(legacy, service.findMatchingConfig("agent-workflow-release.tar"));
    }

    @Test
    void rejectsAmbiguityInExactBindingsAndCompatibleRules() {
        String fileName = "agent-workflow.tar";
        String exactPattern = "^" + Pattern.quote(fileName) + "$";
        DeployConfig lgh = releaseConfig(1L, "agent-workflow", "PYTHON_SCRIPT", exactPattern);
        DeployConfig duplicate = releaseConfig(2L, "duplicate", "PYTHON_SCRIPT", exactPattern);
        DeployConfig legacy = releaseConfig(3L, "legacy", "BACKEND", "agent-workflow.*");
        DeployConfig otherLegacy = releaseConfig(4L, "legacy-2", "BACKEND", "agent.*");
        when(deployConfigMapper.selectList(any())).thenReturn(Arrays.asList(lgh, duplicate, legacy),
                Arrays.asList(legacy, otherLegacy));

        assertNull(service.findMatchingConfig(fileName));
        assertNull(service.findMatchingConfig(fileName));
    }

    private DeployConfig releaseConfig(Long id, String code, String type, String rule) {
        DeployConfig config = config(id, code);
        config.setDeployType(type);
        config.setFilePattern(rule);
        return config;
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
