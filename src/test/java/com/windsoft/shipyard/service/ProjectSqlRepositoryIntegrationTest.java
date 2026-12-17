package com.windsoft.shipyard.service;

import com.windsoft.shipyard.ShipyardApplication;
import com.windsoft.shipyard.dto.DatabaseModels.*;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.*;
import com.windsoft.shipyard.entity.*;
import java.nio.file.*;
import java.sql.DriverManager;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockMultipartFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 用真实隔离SQLite台账与执行目标验证SQL批次、目标隔离和重启恢复
 */
class ProjectSqlRepositoryIntegrationTest {
    @TempDir Path temp;
    private ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(ShipyardApplication.class).web(WebApplicationType.SERVLET).run(
            "--server.port=0","--server.address=127.0.0.1","--spring.datasource.url=jdbc:sqlite:"+temp.resolve("platform.db"),
            "--app.database.require-existing=false","--app.resource-root="+temp,"--app.upload-dir="+temp.resolve("uploads"),
            "--app.auth.store="+temp.resolve("users.json"),"--app.auth.login-store="+temp.resolve("logins.json"),
            "--app.project-console.store="+temp.resolve("projects.json"),"--app.runtime-management.store="+temp.resolve("runtime.json"),
            "--app.database-console.store="+temp.resolve("connections.json"),"--app.platform-update.store="+temp.resolve("defaults.json"),"--logging.level.root=ERROR");
    }
    private DeployConfig config(ConfigurableApplicationContext ctx) {
        DeployConfig c=new DeployConfig(); c.setCode("sql-demo"); c.setName("SQL demo"); c.setDeployPath(temp.resolve("sources").toString());
        c.setFilePattern(".*"); c.setDeployType("BACKEND"); c.setCommand("echo manual"); c.setCommandExecutor("AUTO");
        return ctx.getBean(DeployConfigService.class).saveConfig(c);
    }
    private MockMultipartFile sql(String name,String text) { return new MockMultipartFile("file",name,"application/sql",text.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
    private DatabaseConnectionService connections() throws Exception {
        DatabaseConnectionService c=mock(DatabaseConnectionService.class); DatabaseConnectionService.Definition d=new DatabaseConnectionService.Definition();
        d.setId("isolated"); d.setName("test"); d.setHost("localhost"); d.setPort(3306); d.setType("MYSQL"); d.setDatabase("test"); d.setUsername("tester");
        when(c.definition("isolated")).thenReturn(d); when(c.targetDatabase(any(),nullable(String.class))).thenAnswer(call -> call.getArgument(0));
        when(c.open(any())).thenAnswer(call -> DriverManager.getConnection("jdbc:sqlite:"+temp.resolve("target.db")));
        when(c.safeError(any(),any())).thenAnswer(call -> ((Exception)call.getArgument(1)).getMessage()); return c;
    }
    private ProjectSqlRepositoryService service(ConfigurableApplicationContext ctx,DatabaseConnectionService connections,DatabaseExecutionService executor) {
        return new ProjectSqlRepositoryService(ctx.getBean(ProjectSqlScriptRecordService.class),ctx.getBean(ProjectSqlExecutionRecordService.class),
                ctx.getBean(DeployConfigService.class),ctx.getBean(ProjectResourceStorage.class),connections,executor,ctx.getBean(org.springframework.transaction.support.TransactionTemplate.class));
    }
    private BatchInput input(Long... ids) { BatchInput in=new BatchInput(); in.setScriptIds(Arrays.asList(ids)); in.setConnectionId("isolated"); in.setSchema("test"); in.setConfirmed(true); return in; }
    private BatchView waitFor(ProjectSqlRepositoryService service,Long id,String batch) throws Exception {
        for (int i=0;i<100;i++) { BatchView view=service.batch(id,batch); if(!"RUNNING".equals(view.getState()))return view; Thread.sleep(60); }
        throw new AssertionError("batch did not finish");
    }
    @Test
    void executesInOrderSkipsSuccessfulAndStopsAtFailureWithPersistentHistory() throws Exception {
        try(ConfigurableApplicationContext ctx=start()) {
            DeployConfig c=config(ctx); DatabaseConnectionService connections=connections();
            DatabaseExecutionService executor=new DatabaseExecutionService(connections,mock(FileManagerService.class));
            ProjectSqlRepositoryService service=service(ctx,connections,executor);
            try {
                ProjectSqlScript init=service.upload(c.getId(),sql("001.sql","CREATE TABLE sample(id INTEGER); INSERT INTO sample VALUES(1);"));
                ProjectSqlScript fail=service.upload(c.getId(),sql("002.sql","INVALID SQL;"));
                ProjectSqlScript later=service.upload(c.getId(),sql("003.sql","INSERT INTO sample VALUES(3);"));
                BatchInput in=input(init.getId()); in.setConfirmed(false); assertThrows(IllegalArgumentException.class,()->service.submit(c.getId(),in)); in.setConfirmed(true);
                in.setExpectedHashes(Collections.singletonMap(init.getId(), "changed"));
                assertThrows(IllegalArgumentException.class, () -> service.submit(c.getId(), in));
                in.setExpectedHashes(Collections.singletonMap(init.getId(), init.getSha256()));
                assertEquals("SUCCESS",waitFor(service,c.getId(),service.submit(c.getId(),in).getId()).getState());
                BatchView skipped=waitFor(service,c.getId(),service.submit(c.getId(),in).getId()); assertEquals("SKIPPED",skipped.getExecutions().get(0).getState());
                assertTrue(service.list(c.getId(),"isolated",null,"test").stream().filter(view -> init.getId().equals(view.getScript().getId())).findFirst().get().isExecuted());
                assertTrue(service.list(c.getId(),"isolated",null,null).stream().filter(view -> init.getId().equals(view.getScript().getId())).findFirst().get().isExecuted());
                assertFalse(service.list(c.getId(),"isolated",null,"other").stream().filter(view -> init.getId().equals(view.getScript().getId())).findFirst().get().isExecuted());
                BatchView failed=waitFor(service,c.getId(),service.submit(c.getId(),input(fail.getId(),later.getId())).getId());
                assertEquals("FAILED",failed.getState()); assertEquals("FAILED",failed.getExecutions().get(0).getState());
                assertEquals("NOT_RUN",failed.getExecutions().get(1).getState()); assertNotNull(failed.getExecutions().get(0).getError());
                try(java.sql.Connection db=DriverManager.getConnection("jdbc:sqlite:"+temp.resolve("target.db"));java.sql.ResultSet r=db.createStatement().executeQuery("SELECT COUNT(*) FROM sample")) { r.next();assertEquals(1,r.getInt(1)); }
                assertEquals(4,service.history(c.getId()).size());
                String json=ctx.getBean(com.fasterxml.jackson.databind.ObjectMapper.class).writeValueAsString(service.all(c.getId()).get(0));
                assertTrue(json.contains("\"id\":\""));
                Files.write(service.path(c.getId(),init.getId()),"DROP TABLE sample;".getBytes());
                assertThrows(IllegalArgumentException.class,()->service.submit(c.getId(),in));
            } finally { service.close();executor.shutdown(); }
        }
    }
    @Test
    void listsNewestUploadsFirstWithStableTiesWithoutChangingExportOrder() throws Exception {
        try (ConfigurableApplicationContext ctx=start()) {
            DeployConfig c=config(ctx);
            ProjectSqlRepositoryService service=ctx.getBean(ProjectSqlRepositoryService.class);
            ProjectSqlScript recent=service.upload(c.getId(),sql("002-recent.sql","SELECT 2;"));
            ProjectSqlScript old=service.upload(c.getId(),sql("001-old.sql","SELECT 1;"));
            ProjectSqlScript tied=service.upload(c.getId(),sql("003-tied.sql","SELECT 3;"));
            ProjectSqlScriptRecordService records=ctx.getBean(ProjectSqlScriptRecordService.class);
            recent.setCreateTime(java.time.LocalDateTime.of(2026,11,19,10,0));
            old.setCreateTime(java.time.LocalDateTime.of(2026,11,18,10,0));
            tied.setCreateTime(recent.getCreateTime());
            assertTrue(records.updateById(recent));
            assertTrue(records.updateById(old));
            assertTrue(records.updateById(tied));
            assertTrue(tied.getId()>recent.getId());
            List<com.windsoft.shipyard.dto.ProjectDeliveryModels.ScriptView> listed=service.list(c.getId(),null,null,null);
            assertEquals(Arrays.asList(tied.getId(),recent.getId(),old.getId()),
                    Arrays.asList(listed.get(0).getScript().getId(),listed.get(1).getScript().getId(),listed.get(2).getScript().getId()));
            assertEquals(Arrays.asList(old.getId(),recent.getId(),tied.getId()),
                    Arrays.asList(service.all(c.getId()).get(0).getId(),service.all(c.getId()).get(1).getId(),service.all(c.getId()).get(2).getId()));
            assertEquals(recent.getId(),service.upload(c.getId(),sql("002-recent.sql","SELECT 2;")).getId());
            assertEquals(recent.getCreateTime(),records.getById(recent.getId()).getCreateTime());
        }
    }
    @Test
    void deletesOnlyOwnedScriptsWithoutExecutionHistory() throws Exception {
        try (ConfigurableApplicationContext ctx = start()) {
            DeployConfig config = config(ctx);
            ProjectSqlRepositoryService service = ctx.getBean(ProjectSqlRepositoryService.class);
            ProjectSqlScript unused = service.upload(config.getId(), sql("unused.sql", "SELECT 1;"));
            ProjectSqlScript executed = service.upload(config.getId(), sql("executed.sql", "SELECT 2;"));
            Path unusedFile = service.path(config.getId(), unused.getId());
            Path executedFile = service.path(config.getId(), executed.getId());
            ProjectSqlExecution record = new ProjectSqlExecution();
            record.setConfigId(config.getId());
            record.setScriptId(executed.getId());
            record.setScriptHash(executed.getSha256());
            record.setBatchId("finished");
            record.setTargetKey("target");
            record.setConnectionId("isolated");
            record.setState("SUCCESS");
            assertTrue(ctx.getBean(ProjectSqlExecutionRecordService.class).save(record));

            assertThrows(IllegalArgumentException.class, () -> service.delete(config.getId(), executed.getId()));
            assertTrue(Files.isRegularFile(executedFile));
            assertEquals(1, service.history(config.getId()).size());
            service.delete(config.getId(), unused.getId());
            assertFalse(Files.exists(unusedFile));
            assertEquals(1, service.all(config.getId()).size());
            assertThrows(IllegalArgumentException.class, () -> service.delete(config.getId(), unused.getId()));
        }
    }

    @Test
    void restartMarksUnknownExecutionsInterruptedAndRetainsScripts() throws Exception {
        Long projectId;
        try(ConfigurableApplicationContext ctx=start()) {
            DeployConfig c=config(ctx); projectId=c.getId(); ProjectSqlScript script=ctx.getBean(ProjectSqlRepositoryService.class).upload(c.getId(),sql("001.sql","SELECT 1;"));
            ProjectSqlExecution record=new ProjectSqlExecution(); record.setConfigId(c.getId()); record.setScriptId(script.getId()); record.setScriptHash(script.getSha256());
            record.setBatchId("interrupted"); record.setTargetKey("target"); record.setConnectionId("isolated"); record.setState("RUNNING");
            ctx.getBean(ProjectSqlExecutionRecordService.class).save(record);
        }
        try(ConfigurableApplicationContext ctx=start()) {
            ProjectSqlRepositoryService service=ctx.getBean(ProjectSqlRepositoryService.class);
            assertEquals("INTERRUPTED",service.history(projectId).get(0).getState()); assertNotNull(service.history(projectId).get(0).getFinishedAt());
            assertEquals(1,service.all(projectId).size()); assertFalse(service.list(projectId,null,null,null).get(0).isExecuted());
        }
    }
}
