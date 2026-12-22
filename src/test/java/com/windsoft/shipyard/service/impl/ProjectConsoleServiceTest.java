package com.windsoft.shipyard.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.*;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.service.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 工作目录边界、脚本安装、参数注入和导出脱敏回归测试
 */
class ProjectConsoleServiceTest {
    @TempDir Path temp;
    private ProjectConsoleService service;
    private final ConsoleRelationalStore store=ConsoleStoreFixture.create();
    private DeployConfig config;
    private ObjectMapper mapper=new ObjectMapper();
    @BeforeEach void setup() throws Exception {
        DeployConfigService configs=mock(DeployConfigService.class);config=new DeployConfig();config.setId(7L);config.setCode("example");config.setName("Example");config.setDeployType("BACKEND");config.setCommandExecutor("BASH");
        when(configs.requireConfig(7L)).thenReturn(config);
        service=new ProjectConsoleService(store,mapper,configs);
        ProjectConsoleSettings roots=new ProjectConsoleSettings();roots.setJavaRoot(Files.createDirectory(temp.resolve("java")).toString());roots.setPythonRoot(Files.createDirectory(temp.resolve("python")).toString());service.roots(roots);config.setDeployPath(temp.resolve("java/sources").toString());
    }
    @Test void managedDependencyPolicyOverridesOnlyPythonProcessEnvironment() throws Exception {
        PythonDependencyRepository repository = new PythonDependencyRepository(temp.resolve("dependency-policy.json").toString(), mapper);
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings(); settings.setDirectory(Files.createDirectory(temp.resolve("dependencies")).toString()); settings.setAutoPull(false); repository.configure(settings);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "dependencyRepository", repository);
        ProjectProfile profile = new ProjectProfile(); profile.setRuntime("PYTHON"); profile.setScript("");
        Parameter online = new Parameter(); online.setName("PYTHON_ONLINE"); online.setValue("true"); profile.getParameters().add(online);
        service.profile(7L, profile);
        Map<String, String> env = service.environment(7L, null);
        assertEquals("false", env.get("PYTHON_ONLINE"));
        assertEquals(temp.resolve("dependencies/install-cache").toString(), env.get("UV_CACHE_DIR"));
        assertFalse(env.get("SHIPYARD_PARAMETER_NAMES").contains("UV_CACHE_DIR"));
        assertFalse(env.get("SHIPYARD_PARAMETER_NAMES").contains("SHIPYARD_DEPENDENCY_RESOURCES"));
        profile.setRuntime("JAVA"); service.profile(7L, profile);
        assertFalse(service.environment(7L, null).containsKey("SHIPYARD_DEPENDENCY_RESOURCES"));
    }
    @Test void dependencyRepositorySynchronizesBuiltinHelperAndBacksUpOldBytes() throws Exception {
        PythonDependencyRepository repository = new PythonDependencyRepository(temp.resolve("repository-policy.json").toString(), mapper);
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings(); settings.setDirectory(Files.createDirectory(temp.resolve("repository")).toString()); repository.configure(settings);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "dependencyRepository", repository);
        config.setDeployPath(temp.resolve("python/sources").toString());
        ProjectProfile profile = new ProjectProfile(); profile.setRuntime("PYTHON"); profile.setScript("shipyard-python-start.sh"); service.profile(7L, profile);
        assertTrue(service.environment(7L, null).containsKey("SHIPYARD_DEPENDENCY_RESOURCES"));
        Path helper = temp.resolve("python/scripts/runtime-tools.py"); byte[] custom = "# preserved customization".getBytes(java.nio.charset.StandardCharsets.UTF_8); Files.write(helper, custom);
        assertTrue(service.environment(7L, null).containsKey("SHIPYARD_DEPENDENCY_RESOURCES"));
        assertBundled(helper, "runtime-tools.py"); assertBackup(temp.resolve("python"), custom);
    }
    @Test void builtinWheelCollectionOnlyUsesAnExplicitServiceValueToOverrideRepositoryPolicy() throws Exception {
        PythonDependencyRepository repository = new PythonDependencyRepository(
                temp.resolve("dependency-policy.json").toString(), mapper);
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings();
        settings.setDirectory(Files.createDirectory(temp.resolve("repository")).toString());
        settings.setAutoPull(true);
        repository.configure(settings);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "dependencyRepository", repository);
        config.setDeployPath(temp.resolve("python/sources").toString());
        ProjectProfile profile = new ProjectProfile();
        profile.setRuntime("PYTHON");
        profile.setScript("shipyard-python-start.sh");
        Parameter online = new Parameter();
        online.setName("PYTHON_ONLINE");
        online.setDefaultValue("false");
        profile.getParameters().add(online);
        service.profile(7L, profile);

        Map<String, String> inherited = service.environment(7L, null);
        assertEquals("true", inherited.get("PYTHON_ONLINE"));
        assertEquals("", inherited.get("SHIPYARD_DEPENDENCY_PROJECT_ONLINE"));

        online.setValue("false");
        service.profile(7L, profile);
        assertEquals("false", service.environment(7L, null).get("SHIPYARD_DEPENDENCY_PROJECT_ONLINE"));
    }
    @Test void bundledPythonLaunchDoesNotReadTheSharedRepository() throws Exception {
        PythonDependencyRepository repository = mock(PythonDependencyRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "dependencyRepository", repository);
        config.setDeployPath(temp.resolve("python/sources").toString());
        ProjectProfile profile = new ProjectProfile();
        profile.setRuntime("PYTHON");
        profile.setScript("shipyard-python-start.sh");
        service.profile(7L, profile);

        Map<String, String> environment = service.environment(7L, null, "FULL");
        assertEquals("FULL", environment.get("SHIPYARD_DEPENDENCY_MODE"));
        assertFalse(environment.containsKey("SHIPYARD_DEPENDENCY_RESOURCES"));
        verifyNoInteractions(repository);
    }
    @Test void installsCurrentBuiltinWithBackupAndGuardsTraversal() throws Exception {
        assertEquals(Collections.singletonList("shipyard-java-start.sh"),service.install("JAVA"));
        assertTrue(Files.isRegularFile(temp.resolve("java/scripts/shipyard-java-start.sh")));
        assertTrue(Files.isDirectory(temp.resolve("java/sources")));
        Files.write(temp.resolve("java/scripts/shipyard-java-start.sh"), "# preserved-custom-script".getBytes());
        service.install("JAVA");
        assertBundled(temp.resolve("java/scripts/shipyard-java-start.sh"), "shipyard-java-start.sh");
        assertBackup(temp.resolve("java"), "# preserved-custom-script".getBytes());
        assertTrue(Files.isRegularFile(temp.resolve("python/scripts/shipyard-python-start.sh")));
        assertTrue(Files.isRegularFile(temp.resolve("python/scripts/runtime-tools.py")));
        assertThrows(IllegalArgumentException.class,()->service.upload("JAVA",new MockMultipartFile("file","../evil.sh","text/plain","echo bad".getBytes())));
        assertThrows(IllegalArgumentException.class,()->service.upload("JAVA",new MockMultipartFile("file","runtime-tools.py","text/plain","echo bad".getBytes())));
    }
    @Test void standardJavaAndPythonInstallSourcesDirectoriesAndKeepCustomScripts() throws Exception {
        for (String runtime : Arrays.asList("JAVA", "PYTHON")) {
            String folder = runtime.toLowerCase(Locale.ROOT);
            String launcher = "JAVA".equals(runtime) ? "shipyard-java-start.sh" : "shipyard-python-start.sh";
            Path work = temp.resolve(folder);
            assertTrue(Files.isDirectory(work.resolve("sources")));
            assertFalse(Files.exists(work.resolve("source")));
            String installed = new String(Files.readAllBytes(work.resolve("scripts").resolve(launcher)), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(installed.contains("$root/sources"));
            assertFalse(installed.contains("$root/source/"));
            assertFalse(installed.contains("for dir in source "));
            byte[] custom = "#!/bin/bash\necho preserved-custom-script\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(work.resolve("scripts").resolve(launcher), custom);
            service.install(runtime);
            assertBundled(work.resolve("scripts").resolve(launcher), launcher);
            assertBackup(work, custom);
        }
    }
    @Test void standardJavaAndPythonValidateSourcesOnSaveAndBeforeDeployment() throws Exception {
        for (String runtime : Arrays.asList("JAVA", "PYTHON")) {
            Path work = temp.resolve(runtime.toLowerCase(Locale.ROOT));
            ProjectProfile profile = new ProjectProfile();
            profile.setRuntime(runtime);
            profile.setScript("JAVA".equals(runtime) ? "shipyard-java-start.sh" : "shipyard-python-start.sh");
            config.setDeployPath(work.resolve("sources").toString());
            service.profile(7L, profile);
            assertDoesNotThrow(() -> service.validateConfiguration(config));
            assertDoesNotThrow(() -> service.validateTarget(7L));
            assertTrue(service.command(7L).contains(profile.getScript()));
            config.setDeployPath(work.resolve("source").toString());
            assertDoesNotThrow(() -> service.profile(7L, profile));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> service.validateConfiguration(config)).getMessage().contains(work.resolve("sources").toString()));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> service.validateTarget(7L)).getMessage().contains("sources"));
        }
    }
    @Test void customAndNewProjectsDoNotRequireBuiltinSourcesDirectory() {
        config.setDeployPath(temp.resolve("custom").toString());
        assertDoesNotThrow(() -> service.validateConfiguration(config));
        config.setId(null);
        assertDoesNotThrow(() -> service.validateConfiguration(config));
    }
    @Test void savingProjectRejectsStaticMechanismWhenBuiltinScriptIsSelected() {
        ProjectProfile profile = new ProjectProfile();
        profile.setRuntime("JAVA");
        profile.setScript("shipyard-java-start.sh");
        service.profile(7L, profile);
        config.setDeployType("FRONTEND");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.validateConfiguration(config)).getMessage().contains("发布机制"));
    }
    @Test void existingSingularDirectoryIsNotMovedOrDeleted() throws Exception {
        Path legacy = Files.createDirectory(temp.resolve("python/source"));
        Path artifact = Files.write(legacy.resolve("existing.tar"), new byte[]{1, 2, 3});
        service.install("PYTHON");
        assertTrue(Files.isDirectory(temp.resolve("python/sources")));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(artifact));
    }
    @Test void uniqueLaunchersNeverOverwriteExistingGenericProjectScripts() throws Exception {
        for (String runtime : Arrays.asList("JAVA", "PYTHON")) {
            Path work = temp.resolve(runtime.toLowerCase(Locale.ROOT));
            String generic = "JAVA".equals(runtime) ? "start-java.sh" : "start-python-container.sh";
            String unique = "JAVA".equals(runtime) ? "shipyard-java-start.sh" : "shipyard-python-start.sh";
            byte[] projectScript = "#!/bin/bash\necho existing-project-script\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(work.resolve("scripts").resolve(generic), projectScript);
            assertTrue(service.install(runtime).contains(unique));
            assertArrayEquals(projectScript, Files.readAllBytes(work.resolve("scripts").resolve(generic)));
            assertFalse(service.install(runtime).contains(generic));
            assertTrue(Files.isRegularFile(work.resolve("scripts").resolve(unique)));
            assertThrows(IllegalArgumentException.class, () -> service.upload(runtime,
                    new MockMultipartFile("file", generic, "text/plain", "echo no".getBytes())));
        }
    }
    @Test void legacyStandardProfilesResolveUniqueNamesWithoutReadTimeDatabaseWrites() throws Exception {
        for (String runtime : Arrays.asList("JAVA", "PYTHON")) {
            String legacy = "JAVA".equals(runtime) ? "start-java.sh" : "start-python-container.sh";
            String unique = "JAVA".equals(runtime) ? "shipyard-java-start.sh" : "shipyard-python-start.sh";
            ProjectConsoleSettings stored = service.roots();
            ProjectProfile profile = new ProjectProfile();profile.setRuntime(runtime);profile.setScript(legacy);
            stored.getProjects().put("7", profile);store.saveProjectSettings(stored);service.load();
            config.setDeployPath(temp.resolve(runtime.toLowerCase(Locale.ROOT)).resolve("sources").toString());
            clearInvocations(store);
            assertEquals(unique, service.profile(7L).getScript());
            assertTrue(service.command(7L).contains(unique));
            assertEquals(legacy, store.loadProjectSettings().getProjects().get("7").getScript());
            verify(store, never()).saveProjectSettings(any());
            assertEquals(unique, service.profile(7L, profile).getScript());
            assertEquals(unique, store.loadProjectSettings().getProjects().get("7").getScript());
        }
    }
    @Test void customProjectCommandsAreNotReinterpretedAsBuiltinLaunchers() {
        ProjectProfile profile = new ProjectProfile();profile.setRuntime("CUSTOM");profile.setScript("");
        config.setCommand("bash /srv/existing/start-java.sh");
        service.profile(7L, profile);
        assertEquals("", service.command(7L));
        assertEquals("bash /srv/existing/start-java.sh", config.getCommand());
        profile.setRuntime("PYTHON");profile.setScript("shipyard-java-start.sh");
        assertThrows(IllegalArgumentException.class, () -> service.profile(7L, profile));
    }
    @Test void pythonPlatformProfilePersistsDeploymentControlsAndKeepsSecrets() throws Exception {
        config.setDeployPath(temp.resolve("python/sources").toString());
        ProjectProfile profile = new ProjectProfile();
        profile.setRuntime("PYTHON");
        profile.setScript("shipyard-python-start.sh");
        Map<String, String> values = new LinkedHashMap<>();
        values.put("PYTHON_IMAGE", "runtime:test");
        values.put("PYTHON_MOUNTS_JSON", "[\"/resources:/resources:ro\"]");
        values.put("PYTHON_ONLINE", "false");
        values.put("PYWORK_CONTAINER_NAME", "pywork-existing-project");
        values.put("APP_COMMAND_JSON", "[\"python\",\"main.py\",\"all\"]");
        values.put("NACOS_AUTH_PWD", "server-only-profile-test");
        for (Map.Entry<String, String> entry : values.entrySet()) {
            Parameter parameter = new Parameter();
            parameter.setName(entry.getKey());
            parameter.setValue(entry.getValue());
            profile.getParameters().add(parameter);
        }
        ProjectProfile masked = service.profile(7L, profile);
        service.profile(7L, masked);
        service.load();
        Path artifact = temp.resolve("python/sources/example.tar");
        Map<String, String> environment = service.environment(7L, artifact);
        for (Map.Entry<String, String> entry : values.entrySet()) {
            assertEquals(entry.getValue(), environment.get(entry.getKey()));
        }
        assertEquals(artifact.toAbsolutePath().toString(), environment.get("SHIPYARD_ARTIFACT"));
        assertEquals("example", environment.get("SHIPYARD_PROJECT_CODE"));
        assertFalse(service.command(7L).contains("DEPLOY_ARGS"));
        assertFalse(mapper.writeValueAsString(service.export(7L)).contains("server-only-profile-test"));
        String launcher = new String(Files.readAllBytes(temp.resolve("python/scripts/shipyard-python-start.sh")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(launcher.contains("PYTHON_MOUNTS_JSON"));
        assertTrue(launcher.contains("PYTHON_ONLINE"));
        assertTrue(launcher.contains("PYWORK_CONTAINER_NAME"));
    }
    @Test void importsDotenvValuesAndMasksSensitiveParameters() throws Exception {
        String dotenv = "# runtime values\nexport SERVER_PORT=8030\nOPENAI_API_KEY=\"secret-value\"\nLLM_TEMPERATURE=0 # comment\n";
        ProjectProfile imported = service.importEnv(7L, new MockMultipartFile("file", ".env", "text/plain", dotenv.getBytes(StandardCharsets.UTF_8)));
        assertEquals("8030", imported.getParameters().stream().filter(p -> p.getName().equals("SERVER_PORT")).findFirst().get().getValue());
        Parameter masked = imported.getParameters().stream().filter(p -> p.getName().equals("OPENAI_API_KEY")).findFirst().get();
        assertTrue(masked.isSecret());
        assertNull(masked.getValue());
        assertEquals("secret-value", service.environment(7L, null).get("OPENAI_API_KEY"));
        assertEquals("0", service.environment(7L, null).get("LLM_TEMPERATURE"));
    }
    @Test void rejectsMalformedOrProtectedDotenvParameters() {
        assertThrows(IllegalArgumentException.class, () -> service.importEnv(7L,
                new MockMultipartFile("file", ".env", "text/plain", "PATH=/tmp\n".getBytes(StandardCharsets.UTF_8))));
        assertThrows(IllegalArgumentException.class, () -> service.importEnv(7L,
                new MockMultipartFile("file", ".env", "text/plain", "PORT=1\nPORT=2\n".getBytes(StandardCharsets.UTF_8))));
        assertThrows(IllegalArgumentException.class, () -> service.importEnv(7L,
                new MockMultipartFile("file", ".env", "text/plain", "PORT=\"unterminated\n".getBytes(StandardCharsets.UTF_8))));
    }
    @Test void defaultsRemainLiteralAndSecretsNeverExport() throws Exception {
        service.install("JAVA");ProjectProfile p=new ProjectProfile();p.setRuntime("JAVA");p.setScript("shipyard-java-start.sh");
        Parameter port=new Parameter();port.setName("SERVER_PORT");port.setDefaultValue("8080");p.getParameters().add(port);
        Parameter secret=new Parameter();secret.setName("DB_PASSWORD");secret.setDefaultValue("secret-value-123");p.getParameters().add(secret);
        Parameter literal=new Parameter();literal.setName("LITERAL");literal.setDefaultValue("$(touch /tmp/should-not-exist)");p.getParameters().add(literal);
        ProjectProfile view=service.profile(7L,p);assertTrue(view.getParameters().get(1).isSecret());assertEquals("",view.getParameters().get(1).getDefaultValue());
        assertEquals("8080",service.environment(7L,null).get("SERVER_PORT"));assertEquals("secret-value-123",service.environment(7L,null).get("DB_PASSWORD"));
        assertEquals("$(touch /tmp/should-not-exist)",service.environment(7L,null).get("LITERAL"));
        assertFalse(mapper.writeValueAsString(service.export(7L)).contains("secret-value-123"));
        service.profile(7L,view);assertEquals("secret-value-123",service.environment(7L,null).get("DB_PASSWORD"));
        assertTrue(service.command(7L).contains("shipyard-java-start.sh"));
    }
    @Test void rejectsReservedDuplicateMissingAndChangedRoot() throws Exception {
        service.install("JAVA");ProjectProfile p=new ProjectProfile();Parameter v=new Parameter();v.setName("PATH");p.getParameters().add(v);
        assertThrows(IllegalArgumentException.class,()->service.profile(7L,p));v.setName("PORT");v.setRequired(true);
        assertThrows(IllegalArgumentException.class,()->service.profile(7L,p));v.setDefaultValue("8080");p.getParameters().add(v);
        assertThrows(IllegalArgumentException.class,()->service.profile(7L,p));p.getParameters().remove(1);p.setRuntime("JAVA");p.setScript("shipyard-java-start.sh");service.profile(7L,p);
        config.setDeployPath(temp.resolve("other-source").toString());assertThrows(IllegalArgumentException.class,()->service.validateTarget(7L));
    }
    @Test void refusesOverlappingRootsAndCorruptStore() throws Exception {
        ProjectConsoleSettings roots=new ProjectConsoleSettings();roots.setJavaRoot(temp.toString());roots.setPythonRoot(temp.resolve("python").toString());assertThrows(IllegalArgumentException.class,()->service.roots(roots));
        org.mockito.Mockito.when(store.loadProjectSettings()).thenThrow(new IllegalStateException("database unavailable"));assertThrows(IllegalStateException.class,()->service.load());
    }
    @Test void nacosPasswordAliasesAreMaskedAndPreserved() throws Exception {
        ProjectProfile profile=new ProjectProfile();
        for(String name: Arrays.asList("NACOS_AUTH_PWD", "NACOS_CONFIG_PASSWORD", "NACOS_DISCOVERY_PASSWORD", "DATABASE_PASSWD")) {
            Parameter parameter=new Parameter();parameter.setName(name);parameter.setDefaultValue("server-only-test-value");profile.getParameters().add(parameter);
        }
        ProjectProfile masked=service.profile(7L,profile);
        for(Parameter parameter: masked.getParameters()) { assertTrue(parameter.isSecret());assertEquals("",parameter.getDefaultValue()); }
        assertFalse(mapper.writeValueAsString(service.export(7L)).contains("server-only-test-value"));
        service.profile(7L,masked);
        assertEquals("server-only-test-value",service.environment(7L,null).get("NACOS_AUTH_PWD"));
    }

    @Test void legacyUnmarkedNacosPwdIsMaskedOnReadAndRetainedOnSave() throws Exception {
        ProjectConsoleSettings stored=new ProjectConsoleSettings();
        ProjectProfile saved=new ProjectProfile();Parameter password=new Parameter();password.setName("NACOS_AUTH_PWD");password.setDefaultValue("legacy-server-test-value");saved.getParameters().add(password);
        stored.getProjects().put("7",saved);
        store.saveProjectSettings(stored);service.load();
        ProjectProfile view=service.profile(7L);assertTrue(view.getParameters().get(0).isSecret());
        assertFalse(mapper.writeValueAsString(service.export(7L)).contains("legacy-server-test-value"));
        service.profile(7L,view);
        assertEquals("legacy-server-test-value",service.environment(7L,null).get("NACOS_AUTH_PWD"));
    }


    @Test void resolvesStandardWorkspaceAndPersistsLogBindingWithoutSchemaChanges() throws Exception {
        ProjectProfile profile = new ProjectProfile(); profile.setRuntime("JAVA"); profile.setScript("shipyard-java-start.sh");
        service.profile(7L, profile);
        assertEquals(temp.resolve("java/run/example").toString(), service.workspace(7L));
        String file = temp.resolve("not-created-yet.log").toString();
        service.logFile(7L, file);
        service.load();
        assertEquals(file, service.logFile(7L));
        assertFalse(service.environment(7L, null).containsKey("PROJECT_LOG_PATH"));
        assertEquals("JAVA", service.profile(7L).getRuntime());
        service.logFile(7L, ""); assertEquals("", service.logFile(7L));
        assertThrows(IllegalArgumentException.class, () -> service.logFile(7L, "relative.log"));
    }

    @Test void customWorkspaceFallsBackToConfiguredWorkingDirectoryThenDeployPath() {
        assertEquals(config.getDeployPath(), service.workspace(7L));
        config.setWorkingDirectory(temp.resolve("custom").toString());
        assertEquals(config.getWorkingDirectory(), service.workspace(7L));
    }
    @Test void startupAndLaunchSynchronizeWithoutDependencyRepository() throws Exception {
        Path work = temp.resolve("python"), helper = work.resolve("scripts/runtime-tools.py");
        byte[] old = "# previous center helper".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(helper, old);
        service.load();
        assertBundled(helper, "runtime-tools.py"); assertBackup(work, old);
        config.setDeployPath(work.resolve("sources").toString());
        ProjectProfile profile = new ProjectProfile(); profile.setRuntime("PYTHON"); profile.setScript("shipyard-python-start.sh"); service.profile(7L, profile);
        Path launcher = work.resolve("scripts/shipyard-python-start.sh"); Files.delete(launcher);
        assertTrue(service.command(7L).contains("shipyard-python-start.sh")); assertBundled(launcher, "shipyard-python-start.sh");
        Files.write(helper, old); service.environment(7L, null); assertBundled(helper, "runtime-tools.py");
        long before;
        try (java.util.stream.Stream<Path> files = Files.list(work.resolve("scripts/.shipyard-backups"))) { before = files.count(); }
        service.environment(7L, null);
        try (java.util.stream.Stream<Path> files = Files.list(work.resolve("scripts/.shipyard-backups"))) { assertEquals(before, files.count()); }
    }
    private void assertBundled(Path target, String name) throws Exception {
        try (java.io.InputStream input = new org.springframework.core.io.ClassPathResource("runtime/" + name).getInputStream()) {
            assertArrayEquals(org.springframework.util.StreamUtils.copyToByteArray(input), Files.readAllBytes(target));
        }
    }
    private void assertBackup(Path work, byte[] expected) throws Exception {
        try (java.util.stream.Stream<Path> files = Files.list(work.resolve("scripts/.shipyard-backups"))) {
            assertTrue(files.anyMatch(file -> { try { return Arrays.equals(expected, Files.readAllBytes(file)); } catch (java.io.IOException ex) { throw new java.io.UncheckedIOException(ex); } }));
        }
    }
}
