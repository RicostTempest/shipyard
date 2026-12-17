package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.*;
import com.windsoft.shipyard.ShipyardApplication;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.*;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.*;
import com.windsoft.shipyard.dto.DatabaseModels.ConnectionInput;
import com.windsoft.shipyard.dto.DatabaseModels.ExecutionView;
import com.windsoft.shipyard.dto.DatabaseModels.SchemaView;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.BindRequest;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.BindingView;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.ExecuteRequest;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.Search;
import com.windsoft.shipyard.entity.*;
import com.windsoft.shipyard.exception.ResourceNotFoundException;
import com.windsoft.shipyard.mapper.ServiceSqlProgressQueryMapper;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import java.io.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 真实隔离SQLite验证项目ZIP往返、参数合并、不可变SQL及回滚安全
 */
class ProjectDeliveryIntegrationTest {
    @TempDir Path temp;
    private final ObjectMapper mapper=new ObjectMapper();
    private ConfigurableApplicationContext start(String folder) {
        Path root=temp.resolve(folder);
        return new SpringApplicationBuilder(ShipyardApplication.class).web(WebApplicationType.SERVLET).run(
            "--server.port=0","--server.address=127.0.0.1","--spring.datasource.url=jdbc:sqlite:"+root.resolve("platform.db"),
            "--app.database.require-existing=false","--app.resource-root="+root,"--app.upload-dir="+root.resolve("uploads"),
            "--app.auth.store="+root.resolve("users.json"),"--app.auth.login-store="+root.resolve("logins.json"),
            "--app.project-console.store="+root.resolve("projects.json"),"--app.runtime-management.store="+root.resolve("runtime.json"),
            "--app.database-console.store="+root.resolve("connections.json"),"--app.platform-update.store="+root.resolve("defaults.json"),
            "--logging.level.root=ERROR");
    }
    private DeployConfig config(DeployConfigService configs) {
        DeployConfig c=new DeployConfig(); c.setCode("demo"); c.setName("演示项目"); c.setFilePattern(".*\\.jar");
        c.setDeployPath(temp.resolve("sources").toString()); c.setDeployType("BACKEND"); c.setCommand("echo manual-start"); c.setCommandExecutor("AUTO");
        return configs.saveConfig(c);
    }
    private Parameter parameter(String name,String defaultValue,String value) {
        Parameter p=new Parameter(); p.setName(name); p.setLabel(name); p.setDefaultValue(defaultValue); p.setValue(value); return p;
    }
    private MockMultipartFile json(Object value) throws Exception { return new MockMultipartFile("file","demo.json","application/json",mapper.writeValueAsBytes(value)); }
    private MockMultipartFile sql(String name,String body) { return new MockMultipartFile("file",name,"application/sql",body.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }

    @Test
    void serviceSchemaBindingsTrackExecutionsAndStayOutOfVersionImports() throws Exception {
        byte[] zip;
        try (ConfigurableApplicationContext source = start("schema-source")) {
            DeployConfigService configs = source.getBean(DeployConfigService.class);
            Long serviceId = config(configs).getId();
            ProjectSqlScriptRecordService scriptRecords = source.getBean(ProjectSqlScriptRecordService.class);
            ProjectSqlExecutionRecordService executionRecords = source.getBean(ProjectSqlExecutionRecordService.class);
            TransactionTemplate transaction = source.getBean(TransactionTemplate.class);
            DatabaseConnectionService connections = spy(source.getBean(DatabaseConnectionService.class));
            ConnectionInput connection = new ConnectionInput();
            connection.setName("测试数据源");
            connection.setDatabase("catalog");
            connection.setUsername("reader");
            String connectionId = connections.save(null, connection).getId();
            SchemaView catalog = new SchemaView();
            catalog.setSchemas(Arrays.asList("alpha", "beta"));
            doReturn(catalog).when(connections).schemas(connectionId, "");
            DatabaseExecutionService executor = spy(source.getBean(DatabaseExecutionService.class));
            ExecutionView finished = new ExecutionView();
            finished.setId("isolated-execution");
            finished.setState("SUCCESS");
            finished.setFinishedAt(1);
            doReturn(finished).when(executor).submit(any());
            ProjectSqlRepositoryService repository = new ProjectSqlRepositoryService(scriptRecords, executionRecords, configs,
                    source.getBean(ProjectResourceStorage.class), connections, executor, transaction);
            try {
                ProjectSqlScript script = repository.upload(serviceId, sql("001-schema.sql", "SELECT 1;"));
                ServiceSqlSchemaBindingRecordService bindingRecords = source.getBean(ServiceSqlSchemaBindingRecordService.class);
                ServiceSqlSchemaService bindings = new ServiceSqlSchemaService(bindingRecords, scriptRecords, repository, configs,
                        connections, source.getBean(ServiceSqlProgressQueryMapper.class), transaction);
                BindRequest binding = new BindRequest();
                binding.setConnectionId(connectionId);
                binding.setSchemas(Arrays.asList("alpha", "beta"));
                assertEquals(2, bindings.bind(serviceId, binding));
                assertEquals(0, bindings.bind(serviceId, binding));
                binding.setSchemas(Arrays.asList("alpha", "unavailable"));
                assertThrows(IllegalArgumentException.class, () -> bindings.bind(serviceId, binding));

                Search search = new Search();
                search.setSize(1);
                assertEquals(2L, bindings.page(serviceId, search).getTotal());
                search.setCurrent(2);
                assertEquals("beta", bindings.page(serviceId, search).getRecords().get(0).getSchema());
                search.setCurrent(1);
                search.setName("alp");
                BindingView alpha = bindings.page(serviceId, search).getRecords().get(0);
                assertEquals(0, alpha.getCompleted());
                ExecuteRequest execution = new ExecuteRequest();
                execution.setScriptIds(Collections.singletonList(script.getId()));
                execution.setExpectedHashes(Collections.singletonMap(script.getId(), script.getSha256()));
                execution.setConfirmed(true);
                execution.setTargetKey("stale-target");
                Long bindingId = Long.valueOf(alpha.getId());
                assertThrows(IllegalArgumentException.class, () -> bindings.execute(serviceId, bindingId, execution));
                assertThrows(ResourceNotFoundException.class, () -> bindings.execute(999999L, bindingId, execution));
                execution.setTargetKey(alpha.getTargetKey());
                BatchView batch = bindings.execute(serviceId, bindingId, execution);
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while ("RUNNING".equals(batch.getState()) && System.nanoTime() < deadline) {
                    Thread.sleep(25);
                    batch = repository.batch(serviceId, batch.getId());
                }
                assertEquals("SUCCESS", batch.getState());
                assertEquals("alpha", batch.getExecutions().get(0).getSchemaName());
                assertEquals(1, bindings.page(serviceId, search).getRecords().get(0).getCompleted());
                search.setName("beta");
                assertEquals(0, bindings.page(serviceId, search).getRecords().get(0).getCompleted());

                UploadedFile artifact = source.getBean(UploadedFileService.class).saveFile(
                        new MockMultipartFile("file", "demo.jar", "application/java-archive", new byte[] {1, 2, 3}), serviceId);
                ReleaseInput releaseInput = new ReleaseInput();
                releaseInput.setVersion("schema-isolation");
                releaseInput.setArtifactIds(Collections.singletonList(artifact.getId()));
                ProjectReleaseService releases = source.getBean(ProjectReleaseService.class);
                ProjectRelease release = releases.create(serviceId, releaseInput);
                zip = Files.readAllBytes(releases.download(serviceId, release.getId()));
            } finally {
                repository.close();
            }
        }
        try (ConfigurableApplicationContext target = start("schema-target")) {
            ImportResult imported = target.getBean(ProjectReleaseService.class).importFile(
                    new MockMultipartFile("file", "demo.zip", "application/zip", zip));
            assertEquals(1, imported.getAddedScripts());
            assertEquals(0L, target.getBean(ServiceSqlSchemaBindingRecordService.class).count());
            assertEquals(0L, target.getBean(ProjectSqlExecutionRecordService.class).count());
        }
    }

    private byte[] scriptReleaseZip(String folder) throws Exception {
        try (ConfigurableApplicationContext source=start(folder)) {
            DeployConfig c=config(source.getBean(DeployConfigService.class));
            UploadedFile artifact=source.getBean(UploadedFileService.class).saveFile(
                    new MockMultipartFile("file","demo.jar","application/java-archive",new byte[]{1,2,3}),c.getId());
            ProjectSqlRepositoryService scripts=source.getBean(ProjectSqlRepositoryService.class);
            for (String name:Arrays.asList("001-init.sql","002-data.sql","003-new.sql"))
                scripts.upload(c.getId(),sql(name,"SELECT 42;"));
            ReleaseInput input=new ReleaseInput(); input.setVersion("package-priority");
            input.setArtifactIds(Collections.singletonList(artifact.getId()));
            ProjectReleaseService releases=source.getBean(ProjectReleaseService.class);
            ProjectRelease release=releases.create(c.getId(),input);
            return Files.readAllBytes(releases.download(c.getId(),release.getId()));
        }
    }

    @Test
    void zipScriptsReplaceRegisteredAndOrphanFilesAndRepairLocalDamage() throws Exception {
        byte[] zip=scriptReleaseZip("priority-source");
        try (ConfigurableApplicationContext target=start("priority-target")) {
            DeployConfig c=config(target.getBean(DeployConfigService.class));
            ProjectSqlRepositoryService scripts=target.getBean(ProjectSqlRepositoryService.class);
            ProjectSqlScript old=scripts.upload(c.getId(),sql("001-init.sql","SELECT 1;"));
            ProjectSqlScript unrelated=scripts.upload(c.getId(),sql("local-only.sql","SELECT 9;"));
            Path first=scripts.path(c.getId(),old.getId());
            Path orphan=first.resolveSibling("002-data.sql"); Files.write(orphan,"SELECT 2;".getBytes());
            ProjectSqlExecutionRecordService history=target.getBean(ProjectSqlExecutionRecordService.class);
            ProjectSqlExecution prior=new ProjectSqlExecution(); prior.setConfigId(c.getId()); prior.setScriptId(old.getId());
            prior.setScriptHash(old.getSha256()); prior.setBatchId("historical-batch"); prior.setTargetKey("historical-target");
            prior.setConnectionId("historical-connection"); prior.setState("SUCCESS"); assertTrue(history.save(prior));
            ProjectReleaseService releases=target.getBean(ProjectReleaseService.class);
            MockMultipartFile file=new MockMultipartFile("file","demo.zip","application/zip",zip);
            ImportResult imported=releases.importFile(file);
            assertTrue(imported.isUpdated()); assertEquals(2,imported.getAddedScripts());
            assertEquals(4,scripts.all(c.getId()).size());
            ProjectSqlScript updated=scripts.all(c.getId()).stream().filter(s->s.getId().equals(old.getId())).findFirst().get();
            assertNotEquals(old.getSha256(),updated.getSha256()); assertEquals(ProjectResourceStorage.hash(first),updated.getSha256());
            assertEquals((long)"SELECT 42;".length(),updated.getSize().longValue());
            assertArrayEquals("SELECT 42;".getBytes(),Files.readAllBytes(first));
            assertArrayEquals("SELECT 42;".getBytes(),Files.readAllBytes(orphan));
            assertArrayEquals("SELECT 9;".getBytes(),Files.readAllBytes(scripts.path(c.getId(),unrelated.getId())));
            assertEquals(1,history.count()); assertEquals(old.getSha256(),history.getById(prior.getId()).getScriptHash());
            assertFalse(scripts.list(c.getId(),null,null,null).stream().anyMatch(ScriptView::isExecuted));
            assertEquals(0,releases.importFile(file).getAddedScripts());
            Files.write(first,"externally modified".getBytes()); Files.delete(orphan);
            assertEquals(0,releases.importFile(file).getAddedScripts());
            assertArrayEquals("SELECT 42;".getBytes(),Files.readAllBytes(first));
            assertArrayEquals("SELECT 42;".getBytes(),Files.readAllBytes(orphan));
            try (java.util.stream.Stream<Path> paths=Files.list(first.getParent())) {
                assertFalse(paths.anyMatch(p->p.getFileName().toString().startsWith(".sql-")));
            }
        }
    }

    @Test
    void deletedProjectCanBeReimportedOverResidualScripts() throws Exception {
        byte[] zip=scriptReleaseZip("deleted-source");
        try (ConfigurableApplicationContext target=start("deleted-target")) {
            ProjectReleaseService releases=target.getBean(ProjectReleaseService.class);
            DeployConfigService configs=target.getBean(DeployConfigService.class);
            MockMultipartFile file=new MockMultipartFile("file","demo.zip","application/zip",zip);
            ImportResult first=releases.importFile(file);
            Path residual=temp.resolve("deleted-target/db/lib/demo/001-init.sql");
            configs.deleteConfig(first.getConfigId());
            assertFalse(configs.getConfigByCode("demo").isPresent()); assertTrue(Files.exists(residual));
            Files.write(residual,"SELECT -1;".getBytes());
            ImportResult again=releases.importFile(file);
            assertFalse(again.isUpdated()); assertNotEquals(first.getConfigId(),again.getConfigId());
            assertEquals(3,again.getAddedScripts()); assertArrayEquals("SELECT 42;".getBytes(),Files.readAllBytes(residual));
            assertEquals(3,target.getBean(ProjectSqlRepositoryService.class).all(again.getConfigId()).size());
            assertEquals(0,target.getBean(ProjectSqlExecutionRecordService.class).count());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void failedZipImportRestoresReplacedFilesMetadataAndRemovesNewFiles(boolean failAfterCallback) throws Exception {
        byte[] zip=scriptReleaseZip("restore-source-"+failAfterCallback);
        try (ConfigurableApplicationContext target=start("restore-target-"+failAfterCallback)) {
            DeployConfig c=config(target.getBean(DeployConfigService.class));
            ProjectSqlRepositoryService scripts=target.getBean(ProjectSqlRepositoryService.class);
            ProjectSqlScript original=scripts.upload(c.getId(),sql("001-init.sql","SELECT 1;"));
            Path first=scripts.path(c.getId(),original.getId()); Path orphan=first.resolveSibling("002-data.sql");
            Files.write(orphan,"SELECT 2;".getBytes());
            org.springframework.transaction.support.TransactionTemplate realTransaction=target.getBean(org.springframework.transaction.support.TransactionTemplate.class);
            org.springframework.transaction.support.TransactionTemplate transaction=org.mockito.Mockito.spy(realTransaction);
            ProjectSqlRepositoryService importing=org.mockito.Mockito.spy(scripts);
            if (failAfterCallback) {
                org.mockito.Mockito.doAnswer(invocation -> realTransaction.execute(status -> {
                    org.springframework.transaction.support.TransactionCallback<?> callback=invocation.getArgument(0);
                    callback.doInTransaction(status);
                    throw new IllegalStateException("simulated transaction failure");
                })).when(transaction).execute(org.mockito.ArgumentMatchers.any());
            } else {
                org.mockito.Mockito.doAnswer(invocation -> {
                    invocation.callRealMethod();
                    throw new IllegalStateException("simulated script metadata failure");
                }).when(importing).importScript(org.mockito.ArgumentMatchers.eq(c.getId()),
                        org.mockito.ArgumentMatchers.argThat(f->"003-new.sql".equals(f.getOriginalFilename())));
            }
            ProjectReleaseService releases=new ProjectReleaseService(target.getBean(DeployConfigService.class),
                    target.getBean(UploadedFileService.class),target.getBean(ProjectReleaseRecordService.class),
                    target.getBean(ProjectConsoleService.class),importing,target.getBean(ProjectResourceStorage.class),target.getBean(ObjectMapper.class),transaction,
                    target.getBean(DockerImageService.class),target.getBean(CenterCapabilities.class));
            assertThrows(IllegalStateException.class,()->releases.importFile(new MockMultipartFile("file","demo.zip","application/zip",zip)));
            assertArrayEquals("SELECT 1;".getBytes(),Files.readAllBytes(first));
            assertArrayEquals("SELECT 2;".getBytes(),Files.readAllBytes(orphan));
            assertFalse(Files.exists(first.resolveSibling("003-new.sql")));
            assertEquals(1,scripts.all(c.getId()).size()); assertEquals(original.getSha256(),scripts.all(c.getId()).get(0).getSha256());
            assertEquals(0,target.getBean(ProjectReleaseRecordService.class).count());
            assertEquals(0,target.getBean(UploadedFileService.class).count());
            try (java.util.stream.Stream<Path> paths=Files.list(first.getParent())) {
                assertEquals(2,paths.count());
            }
            try (java.util.stream.Stream<Path> paths=Files.list(temp.resolve("restore-target-"+failAfterCallback+"/artifact/demo"))) {
                assertEquals(0,paths.count());
            }
        }
    }

    @Test
    void deletingReleaseRemovesZipAndPersistentRecordButPreservesSources() throws Exception {
        try(ConfigurableApplicationContext context=start("delete-release")) {
            DeployConfig c=config(context.getBean(DeployConfigService.class));
            UploadedFileService artifacts=context.getBean(UploadedFileService.class);
            UploadedFile artifact=artifacts.saveFile(new MockMultipartFile("file","demo.jar","application/java-archive",new byte[]{1,2,3}),c.getId());
            ProjectSqlRepositoryService scripts=context.getBean(ProjectSqlRepositoryService.class);
            ProjectSqlScript script=scripts.upload(c.getId(),sql("001-init.sql","CREATE TABLE sample(id INT);"));
            ProjectReleaseService releases=context.getBean(ProjectReleaseService.class);
            ReleaseInput input=new ReleaseInput(); input.setVersion("delete-me"); input.setArtifactIds(Collections.singletonList(artifact.getId()));
            ProjectRelease release=releases.create(c.getId(),input);
            Path zip=releases.download(c.getId(),release.getId());
            releases.delete(c.getId(),release.getId());
            assertFalse(Files.exists(zip)); assertTrue(releases.list(c.getId()).isEmpty());
            assertNull(context.getBean(ProjectReleaseRecordService.class).getById(release.getId()));
            assertTrue(Files.isRegularFile(Paths.get(artifact.getPath())));
            assertTrue(artifacts.getFileById(artifact.getId()).isPresent());
            assertTrue(Files.isRegularFile(scripts.path(c.getId(),script.getId())));
            assertThrows(IllegalArgumentException.class,()->releases.download(c.getId(),release.getId()));
            assertThrows(IllegalArgumentException.class,()->releases.delete(c.getId(),release.getId()));
            assertNotNull(releases.create(c.getId(),input).getId());
        }
    }
    @Test
    void zipRoundTripMergesParametersResourcesAndScriptsWithoutStarting() throws Exception {
        byte[] zip;
        String commit = "0123456789abcdef0123456789abcdef01234567";
        try (ConfigurableApplicationContext source=start("source")) {
            DeployConfig c=config(source.getBean(DeployConfigService.class));
            ProjectConsoleService console=source.getBean(ProjectConsoleService.class);
            ProjectProfile p=new ProjectProfile(); p.setParameters(Arrays.asList(parameter("KEEP","source-default","source-value"),parameter("NEW","new-default",null),parameter("API_TOKEN","secret-default","secret-value")));
            console.importProfile(c.getId(),p,false);
            UploadedFile a=source.getBean(UploadedFileService.class).saveFile(new MockMultipartFile("file","demo.jar","application/java-archive","jar-data".getBytes()),
                    c.getId(), "release/knowledge", commit, "WORKBENCH");
            assertTrue(Paths.get(a.getPath()).startsWith(temp.resolve("source/artifact/demo")));
            ProjectSqlRepositoryService scripts=source.getBean(ProjectSqlRepositoryService.class);
            ProjectSqlScript first=scripts.upload(c.getId(),sql("001-init.sql","CREATE TABLE sample(id INT);"));
            assertEquals(first.getId(),scripts.upload(c.getId(),sql("001-init.sql","CREATE TABLE sample(id INT);")).getId());
            DeployConfig renamed=source.getBean(DeployConfigService.class).requireConfig(c.getId()); renamed.setCode("renamed");
            assertThrows(IllegalArgumentException.class,()->source.getBean(DeployConfigService.class).saveConfig(renamed));
            assertTrue(Files.exists(temp.resolve("source/db/lib/demo/001-init.sql")));
            assertThrows(IllegalArgumentException.class,()->scripts.upload(c.getId(),sql("001-init.sql","DROP TABLE sample;")));
            ReleaseInput input=new ReleaseInput(); input.setVersion("1.0.0"); input.setArtifactIds(Collections.singletonList(a.getId()));
            ProjectReleaseService service=source.getBean(ProjectReleaseService.class); ProjectRelease r=service.create(c.getId(),input);
            assertThrows(IllegalArgumentException.class,()->service.create(c.getId(),input));
            zip=Files.readAllBytes(service.download(c.getId(),r.getId()));
            assertFalse(new String(zip,java.nio.charset.StandardCharsets.ISO_8859_1).contains("secret-value"));
            try (ZipInputStream in=new ZipInputStream(new ByteArrayInputStream(zip))) {
                ZipEntry e; boolean found=false;
                while((e=in.getNextEntry())!=null) if("project.json".equals(e.getName())) {
                    JsonNode project=mapper.readTree(in); assertEquals("",project.path("profile").path("parameters").get(2).path("defaultValue").asText()); found=true; break;
                }
                assertTrue(found);
            }
        }
        try (ConfigurableApplicationContext target=start("target")) {
            ProjectReleaseService service=target.getBean(ProjectReleaseService.class);
            MockMultipartFile file=new MockMultipartFile("file","demo.zip","application/zip",zip);
            String session = "release-review";
            ImportPreview preview = service.previewImport(file, session);
            assertNull(preview.getConfigId());
            assertEquals("demo", preview.getCode());
            assertFalse(target.getBean(DeployConfigService.class).getConfigByCode("demo").isPresent());
            assertEquals(Arrays.asList("KEEP", "NEW", "API_TOKEN"), preview.getParameters().stream()
                    .map(Parameter::getName).collect(java.util.stream.Collectors.toList()));
            assertTrue(preview.getParameters().get(2).isSecret());
            assertNull(preview.getParameters().get(2).getValue());
            assertTrue(preview.getScripts().get(0).isAdded());
            assertEquals("demo.jar", preview.getArtifacts().get(0).getName());
            assertEquals("release/knowledge", preview.getArtifacts().get(0).getGitBranch());
            assertEquals(commit, preview.getArtifacts().get(0).getGitCommit());
            String entry = preview.getArtifacts().get(0).getEntry();
            assertEquals("CREATE TABLE sample(id INT);", service.previewImportScript(preview.getTicket(), session, "001-init.sql"));
            ImportConfirmation confirmation = new ImportConfirmation();
            confirmation.getParameterValues().put("API_TOKEN", "target-secret");
            assertThrows(IllegalArgumentException.class, () -> service.confirmImport(preview.getTicket(), "other-session", confirmation));
            ImportResult first = service.confirmImport(preview.getTicket(), session, confirmation);
            assertEquals(first, service.confirmImport(preview.getTicket(), session, confirmation));
            assertFalse(first.isUpdated());
            assertEquals(1, first.getAddedArtifacts());
            assertEquals(1, first.getAddedScripts());
            assertNotNull(first.getScriptIds().get("001-init.sql"));
            ProjectConsoleService console=target.getBean(ProjectConsoleService.class); ProjectProfile local=console.profile(first.getConfigId());
            assertEquals("target-secret", console.environment(first.getConfigId(), null).get("API_TOKEN"));
            local.setParameters(Arrays.asList(parameter("KEEP","local-default","local-value"),parameter("REMOVED","old","old-value"),parameter("API_TOKEN","","local-secret")));
            console.importProfile(first.getConfigId(),local,false);
            assertEquals(1,service.list(first.getConfigId()).size());
            byte[] tampered=mutateZip(zip,"resources/0/demo.jar","modified".getBytes());
            assertThrows(IllegalArgumentException.class,()->service.importFile(new MockMultipartFile("file","tampered.zip","application/zip",tampered)));
            assertEquals(1,target.getBean(UploadedFileService.class).getFilesByConfigId(first.getConfigId(),50).size());
            assertArrayEquals(zip,Files.readAllBytes(service.download(first.getConfigId(),service.list(first.getConfigId()).get(0).getId())));
            ImportPreview repeated = service.previewImport(file, session);
            assertEquals(first.getConfigId(), repeated.getConfigId());
            assertEquals(Collections.singletonList("NEW"), repeated.getParameters().stream()
                    .map(Parameter::getName).collect(java.util.stream.Collectors.toList()));
            assertFalse(repeated.getScripts().get(0).isAdded());
            assertFalse(repeated.getScripts().get(0).isChanged());
            service.discardImport(repeated.getTicket(), session);
            assertThrows(IllegalArgumentException.class, () -> service.confirmImport(repeated.getTicket(), session, new ImportConfirmation()));
            ImportResult again=service.importFile(file); assertTrue(again.isUpdated()); assertEquals(1,again.getAddedArtifacts()); assertEquals(0,again.getAddedScripts()); assertEquals(1,service.list(first.getConfigId()).size());
            ProjectProfile merged=console.profile(first.getConfigId());
            assertEquals(Arrays.asList("KEEP","NEW","API_TOKEN"),Arrays.asList(merged.getParameters().get(0).getName(),merged.getParameters().get(1).getName(),merged.getParameters().get(2).getName()));
            assertEquals("local-default",merged.getParameters().get(0).getDefaultValue()); assertEquals("local-value",merged.getParameters().get(0).getValue());
            assertEquals("new-default",merged.getParameters().get(1).getDefaultValue());
            assertEquals("local-secret",console.environment(first.getConfigId(),null).get("API_TOKEN"));
            assertEquals(2,target.getBean(UploadedFileService.class).getFilesByConfigId(first.getConfigId(),50).size());
            assertEquals(0,target.getBean(ProjectSqlExecutionRecordService.class).count());

            assertTrue(target.getBean(ProjectSqlRepositoryService.class).list(first.getConfigId(),null,null,null).stream().noneMatch(ScriptView::isExecuted));
            DeployHistoryService history = target.getBean(DeployHistoryService.class);
            assertTrue(history.getProjectReleaseStates().isEmpty());
            assertNotNull(first.getArtifactIds().get(entry));
            history.createDeployment(first.getArtifactIds().get(entry), first.getConfigId());
            UploadedFileService uploaded = target.getBean(UploadedFileService.class);
            UploadedFile imported = uploaded.getFileById(first.getArtifactIds().get(entry)).orElseThrow(AssertionError::new);
            assertEquals("release/knowledge", imported.getGitBranch());
            assertEquals(commit, imported.getGitCommit());
            assertEquals("WORKBENCH", imported.getBuildSource());
            assertEquals(first.getArtifactIds().get(entry), target.getBean(RuntimeArtifactService.class).current(first.getConfigId()).getFileId());
            assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> uploaded.deleteFile(first.getArtifactIds().get(entry)));
            assertEquals("1.0.0", history.getProjectReleaseStates().get(0).getBaselineVersion());
            assertFalse(history.getProjectReleaseStates().get(0).isIndependentUpdate());

            DeployConfigService configService = target.getBean(DeployConfigService.class);
            DeployConfig localConfig = configService.requireConfig(first.getConfigId());
            localConfig.setFilePattern(".*\\.(jar|tar)");
            configService.saveConfig(localConfig);
            UploadedFile standalone = target.getBean(UploadedFileService.class).saveFile(
                    new MockMultipartFile("file", "demo.tar", ReleaseArtifact.CONTENT_TYPE_PREFIX + "fake",
                            new byte[] {1, 2, 3}), first.getConfigId());
            assertNull(ReleaseArtifact.version(standalone.getContentType()));
            history.createDeployment(standalone.getId(), first.getConfigId());
            assertEquals("1.0.0", history.getProjectReleaseStates().get(0).getBaselineVersion());
            assertTrue(history.getProjectReleaseStates().get(0).isIndependentUpdate());

            RuntimeArtifactService runtimeArtifacts = target.getBean(RuntimeArtifactService.class);
            target.getBean(com.windsoft.shipyard.service.impl.DeploymentRecordPersistenceService.class)
                    .saveRuntimeArtifact(first.getConfigId(), first.getArtifactIds().get(entry));
            assertEquals(first.getArtifactIds().get(entry), runtimeArtifacts.current(first.getConfigId()).getFileId());
            assertTrue(history.getProjectReleaseStates().get(0).isIndependentUpdate());
            assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> uploaded.deleteFile(first.getArtifactIds().get(entry)));
            history.createDeployment(again.getArtifactIds().get(entry), first.getConfigId());
            assertEquals(again.getArtifactIds().get(entry), runtimeArtifacts.current(first.getConfigId()).getFileId());
            assertFalse(history.getProjectReleaseStates().get(0).isIndependentUpdate());
            uploaded.deleteFile(first.getArtifactIds().get(entry));
            assertTrue(UploadedFile.FileStatus.isDeleted(uploaded.getFileById(first.getArtifactIds().get(entry)).get().getStatus()));
        }
    }


    @Test
    void managedJsonAndZipUseTargetWorkspaceAndPreserveExistingLocalParameters() throws Exception {
        List<byte[]> exports = new ArrayList<>();
        byte[] zip;
        try (ConfigurableApplicationContext source = start("managed-source")) {
            ProjectConsoleService console = source.getBean(ProjectConsoleService.class);
            com.windsoft.shipyard.dto.ProjectConsoleSettings roots = new com.windsoft.shipyard.dto.ProjectConsoleSettings();
            roots.setJavaRoot(Files.createDirectories(temp.resolve("old-java")).toString());
            roots.setPythonRoot(Files.createDirectories(temp.resolve("old-python")).toString());
            console.roots(roots);
            for (String runtime : Arrays.asList("JAVA", "PYTHON")) {
                String root = ("JAVA".equals(runtime) ? roots.getJavaRoot() : roots.getPythonRoot()).replace('\\', '/');
                DeployConfig config = new DeployConfig(); config.setCode("managed-" + runtime.toLowerCase()); config.setName(runtime);
                config.setFilePattern(".*"); config.setDeployType("BACKEND"); config.setCommandExecutor("BASH");
                config.setDeployPath(root + "/sources"); config.setWorkingDirectory(root + "/scripts"); config.setCommand("echo managed");
                source.getBean(DeployConfigService.class).saveConfig(config);
                ProjectProfile profile = new ProjectProfile(); profile.setRuntime(runtime);
                profile.setScript("shipyard-" + runtime.toLowerCase() + "-start.sh");
                profile.setParameters(Collections.singletonList(parameter("PROJECT_LOG_PATH", root + "/logs/demo", root + "/logs/demo")));
                console.importProfile(config.getId(), profile, false);
                Map<String, Object> exported = console.export(config.getId());
                assertTrue(exported.containsKey("workspaceMigration"));
                exports.add(mapper.writeValueAsBytes(exported));
            }
            DeployConfig python = source.getBean(DeployConfigService.class).getConfigByCode("managed-python").get();
            UploadedFile artifact = source.getBean(UploadedFileService.class).saveFile(
                    new MockMultipartFile("file", "demo.tar", "application/octet-stream", "unchanged-business-payload".getBytes()), python.getId());
            ReleaseInput input = new ReleaseInput(); input.setVersion("portable-1"); input.setArtifactIds(Collections.singletonList(artifact.getId()));
            ProjectReleaseService releases = source.getBean(ProjectReleaseService.class);
            ProjectRelease release = releases.create(python.getId(), input);
            zip = Files.readAllBytes(releases.download(python.getId(), release.getId()));
        }
        try (ConfigurableApplicationContext target = start("managed-target")) {
            ProjectReleaseService releases = target.getBean(ProjectReleaseService.class);
            DeployConfigService configs = target.getBean(DeployConfigService.class);
            assertThrows(IllegalArgumentException.class, () -> releases.importFile(
                    new MockMultipartFile("file", "managed.json", "application/json", exports.get(0))));
            assertTrue(configs.getAllConfigs().isEmpty());
            ProjectConsoleService console = target.getBean(ProjectConsoleService.class);
            com.windsoft.shipyard.dto.ProjectConsoleSettings roots = new com.windsoft.shipyard.dto.ProjectConsoleSettings();
            roots.setJavaRoot(Files.createDirectories(temp.resolve("new-java")).toString());
            roots.setPythonRoot(Files.createDirectories(temp.resolve("new-python")).toString());
            console.roots(roots);
            for (int i = 0; i < 2; i++) {
                String root = (i == 0 ? roots.getJavaRoot() : roots.getPythonRoot()).replace('\\', '/');
                MockMultipartFile file = i == 0 ? new MockMultipartFile("file", "managed.json", "application/json", exports.get(i))
                        : new MockMultipartFile("file", "managed.zip", "application/zip", zip);
                ImportResult result = releases.importFile(file);
                DeployConfig imported = configs.requireConfig(result.getConfigId());
                assertEquals(root + "/sources", imported.getDeployPath());
                assertEquals(root + "/scripts", imported.getWorkingDirectory());
                assertEquals(root + "/logs/demo", console.profile(imported.getId()).getParameters().get(0).getValue());
                assertEquals(4, result.getWorkspacePathChanges().size());
                assertEquals(root, mapper.valueToTree(console.export(imported.getId())).at("/workspaceMigration/sourceRoot").asText());
                if (i == 1) assertArrayEquals(zip, Files.readAllBytes(releases.download(imported.getId(), releases.list(imported.getId()).get(0).getId())));
                ProjectProfile local = console.profile(imported.getId());
                local.getParameters().get(0).setValue("/local/preserved.log");
                local.getParameters().get(0).setDefaultValue("/local/preserved-default.log");
                console.importProfile(imported.getId(), local, false);
                ImportResult repeated = releases.importFile(file);
                assertEquals("/local/preserved.log", console.profile(imported.getId()).getParameters().get(0).getValue());
                assertEquals(2, repeated.getWorkspacePathChanges().size());
                assertTrue(repeated.getWorkspacePathChanges().stream().noneMatch(change -> change.getField().startsWith("/profile/")));
            }
        }
    }

    private byte[] mutateZip(byte[] source,String target,byte[] replacement) throws Exception {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(ZipInputStream input=new ZipInputStream(new ByteArrayInputStream(source));ZipOutputStream out=new ZipOutputStream(bytes)) {
            ZipEntry entry;
            while((entry=input.getNextEntry())!=null) {
                out.putNextEntry(new ZipEntry(entry.getName()));
                if(target.equals(entry.getName())) out.write(replacement);
                else { byte[] buffer=new byte[8192];int n;while((n=input.read(buffer))!=-1)out.write(buffer,0,n); }
                out.closeEntry();input.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    @Test
    void invalidJsonAndZipTraversalDoNotCreateProjectsOrEscapeStaging() throws Exception {
        try(ConfigurableApplicationContext ctx=start("invalid")) {
            ProjectReleaseService service=ctx.getBean(ProjectReleaseService.class); DeployConfigService configs=ctx.getBean(DeployConfigService.class);
            assertThrows(Exception.class,()->service.importFile(new MockMultipartFile("file","broken.json","application/json","{broken".getBytes())));
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            try(ZipOutputStream zip=new ZipOutputStream(out)) { zip.putNextEntry(new ZipEntry("../escape.sql")); zip.write("DROP TABLE x;".getBytes()); zip.closeEntry(); }
            assertThrows(IllegalArgumentException.class,()->service.importFile(new MockMultipartFile("file","bad.zip","application/zip",out.toByteArray())));
            assertTrue(configs.getAllConfigs().isEmpty()); assertFalse(Files.exists(temp.resolve("escape.sql")));
            try(java.util.stream.Stream<Path> children=Files.list(temp.resolve("invalid/.import-staging"))) { assertEquals(0,children.count()); }
        }
    }

    @Test
    void jsonImportRollsBackProjectAndInMemoryProfileWhenParameterValidationFails() throws Exception {
        try(ConfigurableApplicationContext ctx=start("rollback")) {
            DeployConfigService configs=ctx.getBean(DeployConfigService.class); DeployConfig c=config(configs);
            ProjectConsoleService console=ctx.getBean(ProjectConsoleService.class); ProjectProfile p=new ProjectProfile(); p.setParameters(Collections.singletonList(parameter("KEEP","old","value"))); console.importProfile(c.getId(),p,false);
            Map<String,Object> exported=console.export(c.getId()); exported.put("name","must-not-persist");
            ProjectProfile broken=new ProjectProfile(); broken.setParameters(Collections.singletonList(parameter("PATH","bad","bad"))); exported.put("profile",broken);
            assertThrows(IllegalArgumentException.class,()->ctx.getBean(ProjectReleaseService.class).importFile(json(exported)));
            assertEquals("演示项目",configs.requireConfig(c.getId()).getName()); assertEquals("value",console.profile(c.getId()).getParameters().get(0).getValue());
            Map<String,Object> valid=console.export(c.getId()); valid.put("name","JSON更新成功");
            ImportResult imported=ctx.getBean(ProjectReleaseService.class).importFile(json(valid));
            assertTrue(imported.isUpdated()); assertEquals(0,imported.getAddedArtifacts());
            assertEquals("JSON更新成功",configs.requireConfig(c.getId()).getName());
            assertEquals("value",console.profile(c.getId()).getParameters().get(0).getValue());
            ProjectReleaseService releases = ctx.getBean(ProjectReleaseService.class);
            assertThrows(IllegalArgumentException.class, () -> releases.createFromJson(json(valid)));
            valid.put("code", "created-by-json");
            ImportResult created = releases.createFromJson(json(valid));
            assertFalse(created.isUpdated());
            assertEquals("created-by-json", configs.requireConfig(created.getConfigId()).getCode());
            assertTrue(ctx.getBean(DeployHistoryService.class).getProjectReleaseStates().isEmpty());

        }
    }
    @Test
    void dependencyManifestRoundTripsAndMalformedBaseIsRejectedBeforeWrites() throws Exception {
        byte[] original;
        try(ConfigurableApplicationContext source=start("dependency-source")) {
            DeployConfig c=config(source.getBean(DeployConfigService.class));
            UploadedFile artifact=source.getBean(UploadedFileService.class).saveFile(new MockMultipartFile("file","demo.jar","application/octet-stream",new byte[]{1,2,3}),c.getId());
            ReleaseInput input=new ReleaseInput();input.setVersion("3.0.0");input.setArtifactIds(Collections.singletonList(artifact.getId()));
            ProjectReleaseService service=source.getBean(ProjectReleaseService.class);
            ProjectRelease release=service.create(c.getId(),input);original=Files.readAllBytes(service.download(c.getId(),release.getId()));
        }
        JsonNode manifest;
        try(ZipInputStream stream=new ZipInputStream(new ByteArrayInputStream(original))) {
            ZipEntry entry;manifest=null;
            while((entry=stream.getNextEntry())!=null)if("manifest.json".equals(entry.getName())){manifest=mapper.readTree(stream);break;}
        }
        assertNotNull(manifest);
        com.fasterxml.jackson.databind.node.ObjectNode dependencies=((com.fasterxml.jackson.databind.node.ObjectNode)manifest).putObject("dependencies");
        dependencies.put("mode","DELTA");dependencies.put("targetVersion","3.0.0");dependencies.put("baseVersion","2.0.0");
        dependencies.put("lockSha256",String.join("",Collections.nCopies(64,"a")));dependencies.put("baseLockSha256",String.join("",Collections.nCopies(64,"b")));
        dependencies.putObject("runtime").put("system","Linux");
        byte[] valid=mutateZip(original,"manifest.json",mapper.writeValueAsBytes(manifest));
        dependencies.put("baseLockSha256","invalid");
        byte[] invalid=mutateZip(original,"manifest.json",mapper.writeValueAsBytes(manifest));
        try(ConfigurableApplicationContext target=start("dependency-target")) {
            ProjectReleaseService service=target.getBean(ProjectReleaseService.class);
            assertThrows(IllegalArgumentException.class,()->service.importFile(new MockMultipartFile("file","bad.zip","application/zip",invalid)));
            assertTrue(target.getBean(DeployConfigService.class).getAllConfigs().isEmpty());
            ImportResult result=service.importFile(new MockMultipartFile("file","valid.zip","application/zip",valid));
            UploadedFile importedArtifact = target.getBean(UploadedFileService.class)
                    .getFileById(result.getArtifactIds().values().iterator().next()).orElseThrow(AssertionError::new);
            assertEquals("DELTA", ReleaseArtifact.dependencyMode(importedArtifact.getContentType()));
            assertEquals("3.0.0", ReleaseArtifact.version(importedArtifact.getContentType()));
            assertTrue(result.getMessage().contains("增量"));
            assertTrue(result.getMessage().contains("未启动服务"));
            assertEquals(1,service.list(result.getConfigId()).size());
            // Claimed original digests must never bypass immutable same-version checks.
            dependencies.put("baseLockSha256",String.join("",Collections.nCopies(64,"b")));
            com.fasterxml.jackson.databind.node.ObjectNode artifact=(com.fasterxml.jackson.databind.node.ObjectNode)manifest.path("artifacts").get(0);
            artifact.put("sourceSha256",artifact.path("sha256").asText());
            byte[] forged=mutateZip(original,"manifest.json",mapper.writeValueAsBytes(manifest));
            assertThrows(IllegalArgumentException.class,()->service.importFile(new MockMultipartFile("file","forged.zip","application/zip",forged)));
            assertEquals(1,service.list(result.getConfigId()).size());
        }
    }

}
