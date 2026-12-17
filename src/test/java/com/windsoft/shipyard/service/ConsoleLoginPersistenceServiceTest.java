package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ConsoleSession;
import com.windsoft.shipyard.dto.ConsoleUserRequest;
import com.windsoft.shipyard.dto.WorkbenchLoginRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.*;
import javax.servlet.http.Cookie;
import java.nio.file.*;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 默认账号、跨会话和重启恢复、持久凭证撤销与密码摘要安全测试
 */
class ConsoleLoginPersistenceServiceTest {
    @TempDir Path temp;
    private final ConsoleRelationalStore store = ConsoleStoreFixture.create();

    private ConsoleLoginPersistenceService tokens() {
        ConsoleLoginPersistenceService service = new ConsoleLoginPersistenceService(store, 30, false);
        service.initialize(); return service;
    }
    private ConsoleAuthService accounts(ConsoleLoginPersistenceService tokens) {
        ConsoleAuthService service = new ConsoleAuthService(tokens, store, true, "admin", "admin");
        service.initialize(); return service;
    }
    private ConsoleUserRequest credentials(String password) {
        ConsoleUserRequest input = new ConsoleUserRequest(); input.setUsername("admin"); input.setPassword(password); return input;
    }
    private Cookie token(MockHttpServletResponse response) {
        String header = response.getHeader("Set-Cookie");
        return new Cookie(ConsoleLoginPersistenceService.COOKIE_NAME, header.substring(header.indexOf('=') + 1, header.indexOf(';')));
    }
    private MockHttpServletRequest request(Cookie cookie) {
        MockHttpServletRequest request = new MockHttpServletRequest(); request.setCookies(cookie); return request;
    }

    @Test
    void defaultAdminCanLoginAndCookieIsPersistentHttpOnlySameSiteWithoutPlaintextStorage() throws Exception {
        ConsoleAuthService auth = accounts(tokens());
        MockHttpServletResponse response = new MockHttpServletResponse();
        ConsoleSession session = auth.login(new MockHttpServletRequest(), response, credentials("admin"));
        assertTrue(session.isAuthenticated()); assertTrue(session.isMustChangePassword());
        String cookie = response.getHeader("Set-Cookie");
        assertTrue(cookie.contains("Max-Age=2592000")); assertTrue(cookie.contains("HttpOnly")); assertTrue(cookie.contains("SameSite=Strict"));
        String persisted = new ObjectMapper().writeValueAsString(store.loadTokens());
        assertFalse(persisted.contains(token(response).getValue()));
        String users = new ObjectMapper().writeValueAsString(store.loadAccounts());
        assertFalse(users.contains("\"password\""));
        assertThrows(IllegalArgumentException.class, () -> auth.changePassword("admin", change("admin", "admin")));
    }

    @Test
    void browserReopenAndServerRestartRestoreWithoutPasswordAndLogoutRevokesCopiedToken() {
        ConsoleAuthService auth = accounts(tokens());
        MockHttpServletRequest original = new MockHttpServletRequest(); MockHttpServletResponse response = new MockHttpServletResponse();
        ConsoleSession first = auth.login(original, response, credentials("admin")); Cookie cookie = token(response);
        ConsoleAuthService restarted = accounts(tokens());
        MockHttpServletRequest reopened = request(cookie);
        ConsoleSession restored = restarted.current(reopened);
        assertTrue(restored.isAuthenticated()); assertNotEquals(first.getCsrfToken(), restored.getCsrfToken());
        MockHttpServletResponse logout = new MockHttpServletResponse(); restarted.logout(reopened, logout);
        assertTrue(logout.getHeader("Set-Cookie").contains("Max-Age=0"));
        assertFalse(accounts(tokens()).current(request(cookie)).isAuthenticated());
    }

    @Test
    void changedPasswordInvalidatesPersistedTokenAndExistingConfigurationIsNotOverwritten() {
        ConsoleAuthService auth = accounts(tokens()); MockHttpServletResponse response = new MockHttpServletResponse();
        auth.login(new MockHttpServletRequest(), response, credentials("admin")); Cookie old = token(response);
        auth.changePassword("admin", change("admin", "ChangedPassword2026!"));
        ConsoleAuthService restarted = accounts(tokens());
        assertFalse(restarted.current(request(old)).isAuthenticated());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> restarted.login(new MockHttpServletRequest(), new MockHttpServletResponse(), credentials("admin")));
        assertTrue(restarted.login(new MockHttpServletRequest(), new MockHttpServletResponse(), credentials("ChangedPassword2026!")).isAuthenticated());
    }

    @Test
    void expiredOrTamperedTokenNeverRestoresSession() {
        ConsoleLoginPersistenceService service = tokens(); MockHttpServletResponse response = new MockHttpServletResponse();
        service.issue(new MockHttpServletRequest(), response, "admin", 1L); Cookie cookie = token(response);
        assertNull(service.resolve(request(new Cookie(ConsoleLoginPersistenceService.COOKIE_NAME, "invalid"))));
        ConsoleLoginPersistenceService.TokenStore persisted = store.loadTokens();
        persisted.getEntries().values().forEach(t -> t.setExpiresAt(1)); store.saveTokens(persisted);
        assertNull(tokens().resolve(request(cookie)));
    }

    @Test
    void secureRequestsAndExplicitConfigurationUseSecureCookies() {
        ConsoleLoginPersistenceService service = tokens(); MockHttpServletRequest request = new MockHttpServletRequest(); request.setSecure(true);
        MockHttpServletResponse response = new MockHttpServletResponse(); service.issue(request, response, "admin", 1L);
        assertTrue(response.getHeader("Set-Cookie").contains("Secure"));
    }

    @Test
    void workbenchRotatesOnlyItsInstallationAndRestoresFromDigestsAfterRestart() throws Exception {
        ConsoleAuthService auth = accounts(tokens());
        UUID desktop = UUID.randomUUID();
        UUID laptop = UUID.randomUUID();
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> workbenchLogin(auth, desktop, "admin"));
        auth.changePassword("admin", change("admin", "ChangedPassword2026!"));

        String old = workbenchLogin(auth, desktop, "ChangedPassword2026!");
        String other = workbenchLogin(auth, laptop, "ChangedPassword2026!");
        String current = workbenchLogin(auth, desktop, "ChangedPassword2026!");
        assertNotEquals(old, current);
        assertNotEquals(other, current);
        String persisted = new ObjectMapper().writeValueAsString(store.loadTokens());
        assertFalse(persisted.contains(current));
        assertFalse(persisted.contains(other));

        ConsoleAuthService restarted = accounts(tokens());
        assertFalse(restarted.current(bearer(old)).isAuthenticated());
        assertTrue(restarted.current(bearer(other)).isAuthenticated());
        MockHttpServletRequest request = bearer(current);
        assertTrue(restarted.current(request).isAuthenticated());
        assertNull(request.getSession(false));
        restarted.changePassword("admin", change("ChangedPassword2026!", "ChangedAgain2026!"));
        assertFalse(accounts(tokens()).current(bearer(current)).isAuthenticated());
    }

    private String workbenchLogin(ConsoleAuthService auth, UUID installation, String password) {
        WorkbenchLoginRequest input = new WorkbenchLoginRequest();
        input.setUsername("admin");
        input.setPassword(password);
        input.setInstallationId(installation);
        return auth.loginWorkbench(new MockHttpServletRequest(), input).getToken();
    }

    private MockHttpServletRequest bearer(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        return request;
    }
    private ConsoleUserRequest change(String oldPassword, String next) {
        ConsoleUserRequest request = credentials(next); request.setCurrentPassword(oldPassword); return request;
    }
}
