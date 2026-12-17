package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 业务单元测试使用的关系仓库快照替身；真实 SQL 由集成测试覆盖
 */
public final class ConsoleStoreFixture {
    private ConsoleStoreFixture() { }
    /** 创建提供复制隔离与重载语义的仓库替身。 @return 仓库 mock */
    public static ConsoleRelationalStore create() {
        ConsoleRelationalStore store=mock(ConsoleRelationalStore.class);
        ObjectMapper mapper=new ObjectMapper();
        AtomicReference<Map<String,ConsoleAccount>> accounts=new AtomicReference<>(new LinkedHashMap<>());
        AtomicReference<ConsoleLoginPersistenceService.TokenStore> tokens=new AtomicReference<>(new ConsoleLoginPersistenceService.TokenStore());
        AtomicReference<ProjectConsoleSettings> projects=new AtomicReference<>(new ProjectConsoleSettings());
        AtomicReference<DatabaseConnectionService.Settings> connections=new AtomicReference<>(new DatabaseConnectionService.Settings());
        AtomicReference<DatabaseConnectionService.KeyMaterial> key=new AtomicReference<>();
        AtomicReference<ProjectRuntimeService.Store> bindings=new AtomicReference<>(new ProjectRuntimeService.Store());
        AtomicReference<PlatformUpdateSettings> defaults=new AtomicReference<>();
        when(store.loadAccounts()).thenAnswer(c->{ConsoleAuthService.AccountStore v=new ConsoleAuthService.AccountStore();v.setAccounts(accounts.get());return mapper.convertValue(v,ConsoleAuthService.AccountStore.class).getAccounts();});
        doAnswer(c->{ConsoleAuthService.AccountStore v=new ConsoleAuthService.AccountStore();v.setAccounts(c.getArgument(0));accounts.set(mapper.convertValue(v,ConsoleAuthService.AccountStore.class).getAccounts());return null;}).when(store).saveAccounts(anyMap());
        when(store.loadTokens()).thenAnswer(c->mapper.convertValue(tokens.get(),ConsoleLoginPersistenceService.TokenStore.class));
        doAnswer(c->{tokens.set(mapper.convertValue(c.getArgument(0),ConsoleLoginPersistenceService.TokenStore.class));return null;}).when(store).saveTokens(any());
        when(store.loadProjectSettings()).thenAnswer(c->mapper.convertValue(projects.get(),ProjectConsoleSettings.class));
        doAnswer(c->{projects.set(mapper.convertValue(c.getArgument(0),ProjectConsoleSettings.class));return null;}).when(store).saveProjectSettings(any());
        when(store.loadConnections()).thenAnswer(c->mapper.convertValue(connections.get(),DatabaseConnectionService.Settings.class));
        doAnswer(c->{connections.set(mapper.convertValue(c.getArgument(0),DatabaseConnectionService.Settings.class));return null;}).when(store).saveConnections(any());
        when(store.loadKey()).thenAnswer(c->mapper.convertValue(key.get(),DatabaseConnectionService.KeyMaterial.class));
        doAnswer(c->{key.set(mapper.convertValue(c.getArgument(0),DatabaseConnectionService.KeyMaterial.class));return null;}).when(store).saveKey(any());
        when(store.loadBindings()).thenAnswer(c->mapper.convertValue(bindings.get(),ProjectRuntimeService.Store.class).getBindings());
        doAnswer(c->{ProjectRuntimeService.Store v=new ProjectRuntimeService.Store();v.setBindings(c.getArgument(0));bindings.set(mapper.convertValue(v,ProjectRuntimeService.Store.class));return null;}).when(store).saveBindings(anyMap());
        when(store.loadPlatformDefaults()).thenAnswer(c->mapper.convertValue(defaults.get(),PlatformUpdateSettings.class));
        doAnswer(c->{defaults.set(mapper.convertValue(c.getArgument(0),PlatformUpdateSettings.class));return null;}).when(store).savePlatformDefaults(any());
        return store;
    }
}
