package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.ShipyardApplication;
import com.windsoft.shipyard.dto.*;
import com.windsoft.shipyard.dto.DatabaseModels.*;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.*;
import com.windsoft.shipyard.entity.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import javax.sql.DataSource;
import javax.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 使用真实 SQLite 验证规范表、旧文件迁移、事务回滚及完全脱离 JSON 后的重启
 */
class ConsoleRelationalStoreIntegrationTest {
    @TempDir Path temp;
    private final ObjectMapper mapper=new ObjectMapper();

    private ConfigurableApplicationContext start(){
        return new SpringApplicationBuilder(ShipyardApplication.class).web(WebApplicationType.SERVLET).run(
            "--server.port=0","--server.address=127.0.0.1",
            "--spring.datasource.url=jdbc:sqlite:"+temp.resolve("console.db"),"--app.database.require-existing=false",
            "--app.upload-dir="+temp.resolve("uploads"),"--app.auth.enabled=true",
            "--app.auth.store="+temp.resolve("users.json"),"--app.auth.login-store="+temp.resolve(Files.exists(temp.resolve("users.json.logins.json"))?"users.json.logins.json":"logins.json"),
            "--app.project-console.store="+temp.resolve("projects.json"),"--app.runtime-management.store="+temp.resolve("runtime.json"),
            "--app.database-console.store="+temp.resolve("connections.json"),"--app.platform-update.store="+temp.resolve(Files.exists(temp.resolve("projects.json.platform-update.json"))?"projects.json.platform-update.json":"defaults.json"),
            "--logging.level.root=WARN","--logging.level.com.windsoft.shipyard=WARN");
    }
    private void write(String file,Object value)throws Exception{mapper.writeValue(temp.resolve(file).toFile(),value);}
    private ConsoleUserRequest credentials(String password){ConsoleUserRequest v=new ConsoleUserRequest();v.setUsername("admin");v.setPassword(password);return v;}
    private ConsoleUserRequest change(){ConsoleUserRequest v=credentials("ChangedPassword2026!");v.setCurrentPassword("admin");return v;}
    private long count(ConfigurableApplicationContext ctx,String table)throws Exception{
        try(Connection c=ctx.getBean(DataSource.class).getConnection();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT count(*) FROM "+table)){r.next();return r.getLong(1);}
    }
    private Map<String,byte[]> legacyBytes()throws Exception{
        Map<String,byte[]> bytes=new LinkedHashMap<>();try(java.util.stream.Stream<Path> files=Files.list(temp)){for(Path p:(Iterable<Path>)files.filter(v->v.toString().endsWith(".json"))::iterator)bytes.put(p.getFileName().toString(),Files.readAllBytes(p));}return bytes;
    }
    private Cookie issue(ConfigurableApplicationContext ctx){
        MockHttpServletResponse response=new MockHttpServletResponse();ctx.getBean(ConsoleAuthService.class).login(new MockHttpServletRequest(),response,credentials("ChangedPassword2026!"));
        String h=response.getHeader("Set-Cookie");return new Cookie(ConsoleLoginPersistenceService.COOKIE_NAME,h.substring(h.indexOf('=')+1,h.indexOf(';')));
    }
    @Test void realWritesSurviveRestartWithoutJsonAndNullClearsArePersisted()throws Exception{
        Cookie cookie;
        String workbenchToken;
        try(ConfigurableApplicationContext ctx=start()){
            ConsoleAuthService auth=ctx.getBean(ConsoleAuthService.class);assertTrue(auth.login(new MockHttpServletRequest(),new MockHttpServletResponse(),credentials("admin")).isAuthenticated());auth.changePassword("admin",change());cookie=issue(ctx);
            WorkbenchLoginRequest workbench = new WorkbenchLoginRequest();
            workbench.setUsername("admin");
            workbench.setPassword("ChangedPassword2026!");
            workbench.setInstallationId(UUID.randomUUID());
            workbenchToken = auth.loginWorkbench(new MockHttpServletRequest(), workbench).getToken();
            DatabaseConnectionService db=ctx.getBean(DatabaseConnectionService.class);ConnectionInput in=new ConnectionInput();in.setName("isolated");in.setDatabase("app");in.setUsername("operator");in.setPassword("database-password-only");ConnectionView view=db.save(null,in);
            assertTrue(view.isPasswordSet());in.setPassword("");in.setClearPassword(true);assertFalse(db.save(view.getId(),in).isPasswordSet());
            assertNull(ctx.getBean(ConsoleDatabaseConnectionService.class).list().get(0).getEncryptedPassword());
            ConsoleRelationalStore store=ctx.getBean(ConsoleRelationalStore.class);ProjectConsoleSettings ps=new ProjectConsoleSettings();ProjectProfile profile=new ProjectProfile();Parameter p=new Parameter();p.setName("PORT");p.setValue("8080");profile.getParameters().add(p);ps.getProjects().put("7",profile);store.saveProjectSettings(ps);
            p.setValue(null);store.saveProjectSettings(ps);assertNull(store.loadProjectSettings().getProjects().get("7").getParameters().get(0).getValue());
            Long parameterId=ctx.getBean(ConsoleProjectParameterService.class).list().get(0).getId();
            p.setValue("");store.saveProjectSettings(ps);assertEquals("",store.loadProjectSettings().getProjects().get("7").getParameters().get(0).getValue());
            assertEquals(parameterId,ctx.getBean(ConsoleProjectParameterService.class).list().get(0).getId(),"Business-key updates must preserve snowflake IDs");
            ProjectRuntimeService.Binding binding=new ProjectRuntimeService.Binding();binding.setType("PROCESS");binding.setRuntimeId("123");binding.setFingerprint("identity");binding.setStartUncertain(true);binding.setControlDisabledReason("verification");
            store.saveBindings(Collections.singletonMap("7",binding));assertTrue(store.loadBindings().get("7").isStartUncertain());
            binding.setRuntimeId(null);binding.setFingerprint(null);binding.setControlDisabledReason(null);binding.setStartUncertain(false);store.saveBindings(Collections.singletonMap("7",binding));
            assertNull(store.loadBindings().get("7").getRuntimeId());assertNull(store.loadBindings().get("7").getFingerprint());assertNull(store.loadBindings().get("7").getControlDisabledReason());assertFalse(store.loadBindings().get("7").isStartUncertain());
            try(Connection c=ctx.getBean(DataSource.class).getConnection();Statement st=c.createStatement();ResultSet r=st.executeQuery("SELECT typeof(create_time),typeof(update_time) FROM console_project_parameter")){r.next();assertEquals("integer",r.getString(1));assertEquals("integer",r.getString(2));}
            assertTrue(legacyBytes().isEmpty(),"Fresh install must never create JSON stores");assertEquals(1,count(ctx,"console_storage_migration"));
        }
        try(ConfigurableApplicationContext ctx=start()){
            MockHttpServletRequest req=new MockHttpServletRequest();req.setCookies(cookie);assertTrue(ctx.getBean(ConsoleAuthService.class).current(req).isAuthenticated());
            MockHttpServletRequest workbenchRequest = new MockHttpServletRequest();
            workbenchRequest.addHeader("Authorization", "Bearer " + workbenchToken);
            assertTrue(ctx.getBean(ConsoleAuthService.class).current(workbenchRequest).isAuthenticated());
            assertNull(workbenchRequest.getSession(false));
            assertEquals(1,ctx.getBean(DatabaseConnectionService.class).list().size());assertFalse(ctx.getBean(DatabaseConnectionService.class).list().get(0).isPasswordSet());
            assertThrows(org.springframework.web.server.ResponseStatusException.class,()->ctx.getBean(ConsoleAuthService.class).login(new MockHttpServletRequest(),new MockHttpServletResponse(),credentials("admin")));
            assertTrue(legacyBytes().isEmpty());
        }
    }
    @Test void importsEveryLegacyDomainOnlyOnceAndPreservesOriginalFiles()throws Exception{
        ConsoleRelationalStore seed=ConsoleStoreFixture.create();ConsoleLoginPersistenceService tokens=new ConsoleLoginPersistenceService(seed,30,false);tokens.initialize();ConsoleAuthService auth=new ConsoleAuthService(tokens,seed,true,"admin","admin");auth.initialize();auth.changePassword("admin",change());
        ConsoleAuthService.AccountStore accounts=new ConsoleAuthService.AccountStore();accounts.setAccounts(seed.loadAccounts());write("users.json",accounts);
        MockHttpServletResponse response=new MockHttpServletResponse();auth.login(new MockHttpServletRequest(),response,credentials("ChangedPassword2026!"));String h=response.getHeader("Set-Cookie");Cookie cookie=new Cookie(ConsoleLoginPersistenceService.COOKIE_NAME,h.substring(h.indexOf('=')+1,h.indexOf(';')));write("logins.json",seed.loadTokens());
        DatabaseConnectionService db=new DatabaseConnectionService(seed);ConnectionInput in=new ConnectionInput();in.setName("legacy");in.setDatabase("app");in.setUsername("operator");in.setPassword("legacy-password-only");db.save(null,in);write("connections.json",seed.loadConnections());write("connections.json.key.json",seed.loadKey());
        ProjectConsoleSettings settings=new ProjectConsoleSettings();settings.setJavaRoot("legacy-java-root");settings.setPythonRoot("legacy-python-root");ProjectProfile profile=new ProjectProfile();Parameter param=new Parameter();param.setName("NACOS_AUTH_PWD");param.setDefaultValue("retained-secret");param.setSecret(true);profile.getParameters().add(param);settings.getProjects().put("42",profile);write("projects.json",settings);
        ProjectRuntimeService.Store runtime=new ProjectRuntimeService.Store();ProjectRuntimeService.Binding b=new ProjectRuntimeService.Binding();b.setType("PROCESS");b.setRuntimeId("123");b.setFingerprint("preserved");runtime.getBindings().put("42",b);write("runtime.json",runtime);write("defaults.json",new PlatformUpdateSettings("platform.jar","legacy-directory","legacy-script"));
        Map<String,byte[]> original=legacyBytes();
        try(ConfigurableApplicationContext ctx=start()){
            ConsoleRelationalStore store=ctx.getBean(ConsoleRelationalStore.class);assertEquals(seed.loadAccounts().get("admin").getPasswordHash(),store.loadAccounts().get("admin").getPasswordHash());assertEquals(seed.loadKey().getKey(),store.loadKey().getKey());
            assertEquals("retained-secret",store.loadProjectSettings().getProjects().get("42").getParameters().get(0).getDefaultValue());assertEquals("preserved",store.loadBindings().get("42").getFingerprint());assertEquals("legacy-directory",store.loadPlatformDefaults().getUploadDirectory());
            MockHttpServletRequest req=new MockHttpServletRequest();req.setCookies(cookie);assertTrue(ctx.getBean(ConsoleAuthService.class).current(req).isAuthenticated());
            assertEquals(1,count(ctx,"console_account"));assertEquals(1,count(ctx,"console_project_profile"));assertEquals(1,count(ctx,"console_project_parameter"));assertEquals(1,count(ctx,"console_database_connection"));assertEquals(1,count(ctx,"console_runtime_binding"));
            for(Map.Entry<String,byte[]> e:original.entrySet())assertArrayEquals(e.getValue(),Files.readAllBytes(temp.resolve(e.getKey())));
        }
        for(String file:original.keySet())Files.write(temp.resolve(file),"deliberately invalid legacy file".getBytes("UTF-8"));
        try(ConfigurableApplicationContext ctx=start()){
            assertEquals(1,ctx.getBean(DatabaseConnectionService.class).list().size());assertEquals("legacy-directory",ctx.getBean(PlatformUpdateSettingsService.class).getStartupDefaults().getUploadDirectory());
            assertTrue(ctx.getBean(ConsoleAuthService.class).login(new MockHttpServletRequest(),new MockHttpServletResponse(),credentials("ChangedPassword2026!")).isAuthenticated());
        }
    }
    @Test void corruptLegacyImportRollsBackAllImportedRowsAndCanRetry()throws Exception{
        ConsoleRelationalStore seed=ConsoleStoreFixture.create();ConsoleLoginPersistenceService tokens=new ConsoleLoginPersistenceService(seed,30,false);ConsoleAuthService auth=new ConsoleAuthService(tokens,seed,true,"admin","admin");auth.initialize();ConsoleAuthService.AccountStore a=new ConsoleAuthService.AccountStore();a.setAccounts(seed.loadAccounts());write("users.json",a);Files.write(temp.resolve("projects.json"),"{broken".getBytes("UTF-8"));
        assertThrows(Exception.class,()->{try(ConfigurableApplicationContext ignored=start()){fail("Corrupt import must fail startup");}});
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+temp.resolve("console.db"));Statement s=c.createStatement()){
            for(String table:Arrays.asList("console_account","console_login_token","console_storage_migration")){try(ResultSet r=s.executeQuery("SELECT count(*) FROM "+table)){r.next();assertEquals(0,r.getInt(1));}}
        }
        Files.delete(temp.resolve("projects.json"));try(ConfigurableApplicationContext ctx=start()){assertEquals(1,count(ctx,"console_account"));assertEquals(1,count(ctx,"console_storage_migration"));}
    }
    @Test void invalidProjectSaveRollsBackAndUniqueConstraintsRejectDuplicates()throws Exception{
        try(ConfigurableApplicationContext ctx=start()){
            ConsoleRelationalStore store=ctx.getBean(ConsoleRelationalStore.class);ProjectConsoleSettings initial=new ProjectConsoleSettings();initial.setJavaRoot("before");store.saveProjectSettings(initial);
            ProjectConsoleSettings invalid=new ProjectConsoleSettings();invalid.setJavaRoot("after");ProjectProfile p=new ProjectProfile();Parameter a=new Parameter();a.setName("DUP");p.getParameters().add(a);p.getParameters().add(a);invalid.getProjects().put("3",p);
            assertThrows(IllegalStateException.class,()->store.saveProjectSettings(invalid));assertEquals("before",store.loadProjectSettings().getJavaRoot());assertTrue(store.loadProjectSettings().getProjects().isEmpty());
            try(Connection c=ctx.getBean(DataSource.class).getConnection();Statement s=c.createStatement()){
                assertThrows(SQLException.class,()->s.executeUpdate("INSERT INTO console_work_directory (id,settings_code,java_root,python_root,create_time,update_time) VALUES (9,'default','','',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"));
                try(ResultSet r=s.executeQuery("PRAGMA integrity_check")){r.next();assertEquals("ok",r.getString(1));}
                try(ResultSet r=s.executeQuery("SELECT sqlite_version()")){r.next();assertEquals("3.42.0",r.getString(1));}
            }
        }
    }
    @Test void invalidCredentialKeyRollsBackAndMatchingKeyCanRetry()throws Exception{
        ConsoleRelationalStore seed=ConsoleStoreFixture.create();DatabaseConnectionService db=new DatabaseConnectionService(seed);
        ConnectionInput in=new ConnectionInput();in.setName("legacy");in.setDatabase("app");in.setUsername("operator");in.setPassword("preserve-me");
        db.save(null,in);write("connections.json",seed.loadConnections());
        assertThrows(Exception.class,()->{try(ConfigurableApplicationContext ignored=start()){fail("Missing key must fail");}});
        DatabaseConnectionService.KeyMaterial wrong=new DatabaseConnectionService.KeyMaterial();wrong.setKey(Base64.getEncoder().encodeToString(new byte[32]));write("connections.json.key.json",wrong);
        assertThrows(Exception.class,()->{try(ConfigurableApplicationContext ignored=start()){fail("Wrong key must fail");}});
        wrong.setKey(null);write("connections.json.key.json",wrong);
        assertThrows(Exception.class,()->{try(ConfigurableApplicationContext ignored=start()){fail("Null key must fail");}});
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+temp.resolve("console.db"));Statement st=c.createStatement()){
            for(String table:Arrays.asList("console_database_connection","console_credential_key","console_storage_migration")){
                try(ResultSet r=st.executeQuery("SELECT count(*) FROM "+table)){r.next();assertEquals(0,r.getInt(1));}
            }
        }
        write("connections.json.key.json",seed.loadKey());
        try(ConfigurableApplicationContext ctx=start()){
            assertEquals(seed.loadConnections().getConnections().values().iterator().next().getEncryptedPassword(),ctx.getBean(ConsoleRelationalStore.class).loadConnections().getConnections().values().iterator().next().getEncryptedPassword());
            assertEquals(1,count(ctx,"console_storage_migration"));
        }
    }
    @Test void rejectsEmptyAndDuplicateLegacyObjectsInsteadOfSilentlyResetting()throws Exception{
        for(String invalid:Arrays.asList("{}","{\"version\":1,\"accounts\":{},\"accounts\":{}}")){
            Files.write(temp.resolve("users.json"),invalid.getBytes("UTF-8"));
            assertThrows(Exception.class,()->{try(ConfigurableApplicationContext ignored=start()){fail("Invalid account input must not reset admin");}});
            try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+temp.resolve("console.db"));Statement st=c.createStatement();ResultSet r=st.executeQuery("SELECT count(*) FROM console_storage_migration")){r.next();assertEquals(0,r.getInt(1));}
        }
    }

    @Test void currentDebugSnapshotMigratesWithoutLosingLegacyState()throws Exception{
        String input=System.getProperty("shipyard.test.legacy-snapshot");
        org.junit.jupiter.api.Assumptions.assumeTrue(input!=null,"Optional read-only-origin acceptance test requires an isolated snapshot path");
        temp=Paths.get(input).toAbsolutePath().normalize();assertTrue(temp.startsWith(Paths.get("outputs").toAbsolutePath().normalize()),"Only task snapshots may be migrated by this test");
        Map<String,byte[]> original=legacyBytes();assertEquals(7,original.size());
        ConsoleAuthService.AccountStore accounts=mapper.readValue(temp.resolve("users.json").toFile(),ConsoleAuthService.AccountStore.class);
        ConsoleLoginPersistenceService.TokenStore tokens=mapper.readValue(temp.resolve("users.json.logins.json").toFile(),ConsoleLoginPersistenceService.TokenStore.class);
        ProjectConsoleSettings projects=mapper.readValue(temp.resolve("projects.json").toFile(),ProjectConsoleSettings.class);
        DatabaseConnectionService.Settings connections=mapper.readValue(temp.resolve("connections.json").toFile(),DatabaseConnectionService.Settings.class);
        DatabaseConnectionService.KeyMaterial key=mapper.readValue(temp.resolve("connections.json.key.json").toFile(),DatabaseConnectionService.KeyMaterial.class);
        ProjectRuntimeService.Store bindings=mapper.readValue(temp.resolve("runtime.json").toFile(),ProjectRuntimeService.Store.class);
        PlatformUpdateSettings defaults=mapper.readValue(temp.resolve("projects.json.platform-update.json").toFile(),PlatformUpdateSettings.class);
        for(int restart=0;restart<2;restart++){
            try(ConfigurableApplicationContext ctx=start()){
                ConsoleRelationalStore store=ctx.getBean(ConsoleRelationalStore.class);
                assertEquals(mapper.valueToTree(accounts.getAccounts()),mapper.valueToTree(store.loadAccounts()));
                assertEquals(mapper.valueToTree(tokens),mapper.valueToTree(store.loadTokens()));
                assertEquals(mapper.valueToTree(projects),mapper.valueToTree(store.loadProjectSettings()));
                assertEquals(mapper.valueToTree(connections),mapper.valueToTree(store.loadConnections()));
                assertEquals(mapper.valueToTree(key),mapper.valueToTree(store.loadKey()));
                assertEquals(mapper.valueToTree(bindings.getBindings()),mapper.valueToTree(store.loadBindings()));
                assertEquals(mapper.valueToTree(defaults),mapper.valueToTree(store.loadPlatformDefaults()));
                assertEquals(connections.getConnections().size(),ctx.getBean(DatabaseConnectionService.class).list().size());
                assertEquals(12,count(ctx,"deploy_config"));assertEquals(23,count(ctx,"uploaded_file"));assertEquals(47,count(ctx,"deploy_history"));assertEquals(47,count(ctx,"deployment_task"));
                ConsoleStorageMigrationRecord record=ctx.getBean(ConsoleStorageMigrationRecordService.class).list().get(0);assertEquals(7,record.getSourceFileCount());
                for(Map.Entry<String,byte[]> file:original.entrySet())assertArrayEquals(file.getValue(),Files.readAllBytes(temp.resolve(file.getKey())));
                assertEquals(original.keySet(),legacyBytes().keySet(),"Migration and reads must not create new JSON stores");
            }
        }
    }

    @Test void stableContainerTargetsAndUnboundHealthProbesPersistInExistingColumns() throws Exception {
        String health="http://127.0.0.1:18120/ready";
        try(ConfigurableApplicationContext ctx=start()) {
            ConsoleRelationalStore store=ctx.getBean(ConsoleRelationalStore.class);
            ProjectRuntimeService.Binding tracked=new ProjectRuntimeService.Binding();
            tracked.setType("CONTAINER");tracked.setRuntimeId("pywork-omni-knowledge");
            tracked.setFingerprint("full-id|created");tracked.setHealthUrl(health);
            ProjectRuntimeService.Binding probe=new ProjectRuntimeService.Binding();probe.setHealthUrl(health);
            Map<String,ProjectRuntimeService.Binding> saved=new LinkedHashMap<>();saved.put("41",tracked);saved.put("42",probe);
            ProjectConsoleSettings logSettings = new ProjectConsoleSettings();
            ProjectProfile logProfile = new ProjectProfile(); Parameter logParameter = new Parameter();
            logParameter.setName("PROJECT_LOG_PATH"); logParameter.setValue("/srv/logs/service.log");
            logProfile.getParameters().add(logParameter); logSettings.getProjects().put("41", logProfile);
            store.saveProjectSettings(logSettings);
            store.saveBindings(saved);
        }
        try(ConfigurableApplicationContext ctx=start()) {
            Map<String,ProjectRuntimeService.Binding> loaded=ctx.getBean(ConsoleRelationalStore.class).loadBindings();
            assertEquals("pywork-omni-knowledge",loaded.get("41").getRuntimeId());
            assertEquals("full-id|created",loaded.get("41").getFingerprint());
            assertEquals("/srv/logs/service.log", ctx.getBean(ConsoleRelationalStore.class).loadProjectSettings().getProjects().get("41").getParameters().get(0).getValue());
            assertEquals(health,loaded.get("42").getHealthUrl());
            assertNull(loaded.get("42").getRuntimeId());assertNull(loaded.get("42").getType());
        }
    }

}
