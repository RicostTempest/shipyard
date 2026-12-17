package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.annotation.PostConstruct;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.servlet.http.*;
import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 统一账号密码认证、哈希持久化、访问人员管理及会话撤销
 */
@Service
public class ConsoleAuthService {
    private static final String CONFIG_MESSAGE_1 = "账号存储版本或内容无效";
    private static final String CONFIG_MESSAGE_2 = "统一登录已停用";
    private static final String CONFIG_MESSAGE_3 = "登录失败次数过多，请在15分钟后重试";
    private static final int MAX_LOGIN_FAILURES = 8;
    private static final int MAX_LOGIN_ORIGINS = 2048;
    private static final String CONFIG_MESSAGE_6 = "账号已存在";
    private static final String CONFIG_MESSAGE_7 = "账号不存在";
    private static final String CONFIG_MESSAGE_8 = "当前账号请使用修改密码入口，不能停用自己";
    private static final String CONFIG_MESSAGE_9 = "不能删除当前账号";
    private static final String CONFIG_MESSAGE_10 = "当前密码不正确";
    private static final String CONFIG_MESSAGE_11 = "至少保留一个启用账号";
    private static final String CONFIG_MESSAGE_12 = "[A-Za-z0-9][A-Za-z0-9._-]{2,63}";
    private static final String CONFIG_MESSAGE_13 = "账号须为3至64位字母、数字、点、短横线或下划线";
    private static final String CONFIG_MESSAGE_14 = "密码长度须为10至128位";
    private static final int MIN_PASSWORD_LENGTH = 10;
    private static final int MAX_PASSWORD_LENGTH = 128;
    private static final String INVALID_PASSWORD_VALUE = "invalid-password";

    private static final String USER="shipyard.user", REVISION="shipyard.revision", CSRF="shipyard.csrf";
    private final ConsoleRelationalStore store;
    private final ConsoleLoginPersistenceService persistentLogin;
    private final boolean enabled;
    private final String defaultUsername, defaultPassword;
    private Map<String, ConsoleAccount> accounts=new LinkedHashMap<>();
    private final Map<String, Attempt> attempts=new LinkedHashMap<>();
    /** 创建账号服务。
     * @param persistentLogin 浏览器持久登录凭证
     * @param store 数据库关系存储
     * @param enabled 是否启用认证
     * @param username 首次初始化账号
     * @param password 首次初始化密码
     */
    public ConsoleAuthService(ConsoleLoginPersistenceService persistentLogin,ConsoleRelationalStore store,
            @Value("${app.auth.enabled:true}") boolean enabled,@Value("${app.auth.default-username:admin}") String username,
            @Value("${app.auth.default-password:admin}") String password) {
        this.persistentLogin=persistentLogin;this.store=store;this.enabled=enabled;
        this.defaultUsername=username;this.defaultPassword=password;
    }
    /** 初始化数据库账号；已有账号不会被启动默认值覆盖。 */
    @PostConstruct
    public synchronized void initialize() {
        if(!enabled) { return; }
        Map<String,ConsoleAccount> stored=store.loadAccounts();
        if(!stored.isEmpty()) {
            AccountStore saved=new AccountStore();saved.setAccounts(stored);
            if(saved.version!=1 || saved.accounts==null || saved.accounts.isEmpty()) { throw new IllegalStateException(CONFIG_MESSAGE_1); }
            accounts=new LinkedHashMap<>(saved.accounts);requireEnabled(accounts);
            for(ConsoleAccount a:accounts.values()) { validateName(a.getUsername());if(a.getSalt()==null || a.getPasswordHash()==null || a.getSalt().length()!=44 || a.getPasswordHash().length()!=44) { throw new IllegalStateException("账号记录缺少密码摘要"); } }
        } else {
            ConsoleAccount account;
            if ("admin".equals(defaultUsername) && "admin".equals(defaultPassword)) {
                account = new ConsoleAccount(); account.setUsername(defaultUsername); account.setEnabled(true);
                assignPassword(account, defaultPassword);
            } else { account=createAccount(defaultUsername,defaultPassword,true); }
            account.setMustChangePassword(true);accounts.put(account.getUsername(),account);persist(accounts);
        }
    }
    /** 查询统一登录开关。
     * @return 是否启用认证
     */
    public boolean isEnabled() { return enabled; }
    /** 读取浏览器会话或工作台令牌，并重新检查账号状态和密码版本。
     * @param request HTTP 请求
     * @return 不含密码的状态
     */
    public synchronized ConsoleSession current(HttpServletRequest request) {
        ConsoleSession result=new ConsoleSession();result.setEnabled(enabled);result.setWorkbenchTokenSupported(enabled);
        if (!enabled) { return result; }
        if (ConsoleLoginPersistenceService.isWorkbenchRequest(request)) {
            ConsoleAccount account = accountFor(persistentLogin.resolveWorkbench(request));
            if (account != null && !account.isMustChangePassword()) setIdentity(result, account, null);
            return result;
        }
        HttpSession session=request.getSession(false);
        if (session == null || session.getAttribute(USER) == null) {
            ConsoleLoginPersistenceService.Token token = persistentLogin.resolve(request);
            ConsoleAccount remembered = accountFor(token);
            if (remembered == null) return result;
            session = request.getSession(true);
            session.setAttribute(USER, remembered.getUsername()); session.setAttribute(REVISION, remembered.getRevision());
            session.setAttribute(CSRF, random()); session.setAttribute("shipyard.expires", token.getExpiresAt());
            session.setMaxInactiveInterval((int)Math.max(1, (token.getExpiresAt() - System.currentTimeMillis()) / 1000));
        }
        Object expires = session.getAttribute("shipyard.expires");
        if (expires instanceof Long && (Long) expires <= System.currentTimeMillis()) { session.invalidate(); return result; }
        ConsoleAccount a=accounts.get(session.getAttribute(USER));
        if(a==null || !a.isEnabled() || !Long.valueOf(a.getRevision()).equals(session.getAttribute(REVISION))) { return result; }
        setIdentity(result, a, (String) session.getAttribute(CSRF));
        return result;
    }
    /** 验证密码并轮换会话；连续失败时限制重试频率。
     * @param request HTTP 请求
     * @param response 持久登录 Cookie 响应
     * @param input 登录字段
     * @return 新会话状态
     * @throws ResponseStatusException 密码错误或尝试过频
     */
    public synchronized ConsoleSession login(HttpServletRequest request,HttpServletResponse response,ConsoleUserRequest input) {
        ConsoleAccount account = verifyLogin(request, input.getUsername(), input.getPassword());
        long expires = persistentLogin.issue(request, response, account.getUsername(), account.getRevision());
        HttpSession previous=request.getSession(false);if(previous!=null) { previous.invalidate(); }
        HttpSession session=request.getSession(true);session.setMaxInactiveInterval((int)Math.max(1,(expires-System.currentTimeMillis())/1000));session.setAttribute("shipyard.expires",expires);session.setAttribute(USER,account.getUsername());session.setAttribute(REVISION,account.getRevision());
        String csrf = random();
        session.setAttribute(CSRF, csrf);
        ConsoleSession result = new ConsoleSession();
        result.setEnabled(true);
        result.setWorkbenchTokenSupported(true);
        setIdentity(result, account, csrf);
        return result;
    }

    /**
     * 核对账号密码，为指定工作台安装颁发令牌。
     * @param request 本次登录请求，用于限制重复尝试
     * @param input 用户名、密码和本机安装标识
     * @return 新工作台令牌及到期时间
     * @throws ResponseStatusException 密码错误、认证停用、尝试过频或需要先改密
     */
    public synchronized WorkbenchLoginResult loginWorkbench(HttpServletRequest request, WorkbenchLoginRequest input) {
        ConsoleAccount account = verifyLogin(request, input.getUsername(), input.getPassword());
        if (account.isMustChangePassword()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请先在云端发布台修改初始密码，再回到工作台登录");
        }
        return persistentLogin.issueWorkbench(account.getUsername(), account.getRevision(), input.getInstallationId());
    }

    private ConsoleAccount verifyLogin(HttpServletRequest request, String username, String password) {
        if(!enabled) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,CONFIG_MESSAGE_2); }
        String key=request.getRemoteAddr();long now=System.currentTimeMillis();attempts.entrySet().removeIf(e -> now-e.getValue().started>900000L);
        Attempt attempt=attempts.get(key);
        if(attempt!=null && attempt.failures>=MAX_LOGIN_FAILURES) { throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,CONFIG_MESSAGE_3); }
        ConsoleAccount a=accounts.get(username);boolean match=verify(password,a==null ? accounts.values().iterator().next() : a);
        if(a==null || !a.isEnabled() || !match) {
            if(attempt==null) { if(attempts.size()>=MAX_LOGIN_ORIGINS) { attempts.remove(attempts.keySet().iterator().next()); }attempt=new Attempt();attempt.started=now;attempts.put(key,attempt); }
            attempt.failures++;throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"账号或密码错误");
        }
        attempts.remove(key);
        return a;
    }
    /**
     * 撤销当前工作台令牌或浏览器凭证。
     * @param request 当前请求
     * @param response 清除凭证的响应
     */
    public synchronized void logout(HttpServletRequest request, HttpServletResponse response) {
        if (ConsoleLoginPersistenceService.isWorkbenchRequest(request)) {
            persistentLogin.revokeWorkbench(request);
            return;
        }
        persistentLogin.revoke(request, response);
        HttpSession session = request.getSession(false); if (session != null) session.invalidate();
    }

    private ConsoleAccount accountFor(ConsoleLoginPersistenceService.Token token) {
        if (token == null) return null;
        ConsoleAccount account = accounts.get(token.getUsername());
        return account != null && account.isEnabled() && account.getRevision() == token.getRevision() ? account : null;
    }

    private void setIdentity(ConsoleSession session, ConsoleAccount account, String csrf) {
        session.setAuthenticated(true);
        session.setUsername(account.getUsername());
        session.setMustChangePassword(account.isMustChangePassword());
        session.setCsrfToken(csrf);
    }
    /** 查询所有同权账号。
     * @return 脱敏账号列表
     */
    public synchronized List<ConsoleUserView> list() { List<ConsoleUserView> result=new ArrayList<>();for(ConsoleAccount a:accounts.values()) { result.add(view(a)); }return result; }
    /** 创建或更新账号，空密码保留已有密码。
     * @param username 账号名称
     * @param input 账号输入
     * @param actor 操作者
     * @param create 是否只允许新建
     * @return 脱敏账号
     * @throws IllegalArgumentException 字段无效或违反账号安全约束
     * @throws ResponseStatusException 非 admin 操作者试图修改 admin 账号
     */
    public synchronized ConsoleUserView save(String username,ConsoleUserRequest input,String actor,boolean create) {
        if ("admin".equals(username) && !"admin".equals(actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "不能修改或创建 admin 账号，请联系管理员本人操作");
        }
        validateName(username);ConsoleAccount old=accounts.get(username);
        if(create && old!=null) { throw new IllegalArgumentException(CONFIG_MESSAGE_6); }
        if(!create && old==null) { throw new IllegalArgumentException(CONFIG_MESSAGE_7); }
        if(username.equals(actor)) { throw new IllegalArgumentException(CONFIG_MESSAGE_8); }
        ConsoleAccount next=old==null ? createAccount(username,input.getPassword(),input.isEnabled()) : copy(old);next.setEnabled(input.isEnabled());
        if(old!=null && input.getPassword()!=null && !input.getPassword().isEmpty()) { setPassword(next,input.getPassword());next.setMustChangePassword(true); }
        if(old==null) { next.setMustChangePassword(true); }
        if(old!=null && old.isEnabled()!=next.isEnabled()) { next.setRevision(next.getRevision()+1); }
        Map<String,ConsoleAccount> updated=new LinkedHashMap<>(accounts);updated.put(username,next);requireEnabled(updated);persist(updated);accounts=updated;return view(next);
    }
    /** 删除非当前账号。
     * @param username 目标账号
     * @param actor 当前账号
     * @throws IllegalArgumentException 删除自己或账号不存在
     * @throws ResponseStatusException 非 admin 操作者试图删除 admin 账号
     */
    public synchronized void delete(String username,String actor) {
        if ("admin".equals(username) && !"admin".equals(actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "admin 是平台更新专用最高权限账号，不能删除");
        }
        if(username.equals(actor)) { throw new IllegalArgumentException(CONFIG_MESSAGE_9); }
        if(!accounts.containsKey(username)) { throw new IllegalArgumentException(CONFIG_MESSAGE_7); }
        Map<String,ConsoleAccount> updated=new LinkedHashMap<>(accounts);updated.remove(username);requireEnabled(updated);persist(updated);accounts=updated;
    }
    /** 核对旧密码后修改，所有旧会话失效。
     * @param username 当前账号
     * @param input 新旧密码
     * @throws IllegalArgumentException 旧密码不正确
     */
    public synchronized void changePassword(String username,ConsoleUserRequest input) {
        ConsoleAccount a=accounts.get(username);if(a==null || !verify(input.getCurrentPassword(),a)) { throw new IllegalArgumentException(CONFIG_MESSAGE_10); }
        ConsoleAccount next=copy(a);setPassword(next,input.getPassword());next.setMustChangePassword(false);Map<String,ConsoleAccount> updated=new LinkedHashMap<>(accounts);updated.put(username,next);persist(updated);accounts=updated;
    }
    private void requireEnabled(Map<String,ConsoleAccount> data) { if(data.values().stream().noneMatch(ConsoleAccount::isEnabled)) { throw new IllegalArgumentException(CONFIG_MESSAGE_11); } }
    private ConsoleUserView view(ConsoleAccount a) { ConsoleUserView v=new ConsoleUserView();v.setUsername(a.getUsername());v.setEnabled(a.isEnabled());v.setMustChangePassword(a.isMustChangePassword());return v; }
    private ConsoleAccount copy(ConsoleAccount a) { ConsoleAccount c=new ConsoleAccount();c.setUsername(a.getUsername());c.setEnabled(a.isEnabled());c.setRevision(a.getRevision());c.setSalt(a.getSalt());c.setPasswordHash(a.getPasswordHash());c.setMustChangePassword(a.isMustChangePassword());return c; }
    private void validateName(String name) { if(name==null || !name.matches(CONFIG_MESSAGE_12)) { throw new IllegalArgumentException(CONFIG_MESSAGE_13); } }
    private ConsoleAccount createAccount(String name,String password,boolean active) { validateName(name);ConsoleAccount a=new ConsoleAccount();a.setUsername(name);a.setEnabled(active);setPassword(a,password);return a; }
    private void setPassword(ConsoleAccount a,String password) { if(password==null || password.length()<MIN_PASSWORD_LENGTH || password.length()>MAX_PASSWORD_LENGTH) { throw new IllegalArgumentException(CONFIG_MESSAGE_14); }assignPassword(a,password); }
    private void assignPassword(ConsoleAccount a,String password) { a.setSalt(random());a.setPasswordHash(hash(password,a.getSalt()));a.setRevision(new SecureRandom().nextLong() & Long.MAX_VALUE); }
    private boolean verify(String password, ConsoleAccount account) {
        boolean validLength = password != null && password.length() <= MAX_PASSWORD_LENGTH;
        String candidate = validLength ? password : INVALID_PASSWORD_VALUE;
        boolean same = MessageDigest.isEqual(hash(candidate, account.getSalt()).getBytes(StandardCharsets.UTF_8),
                account.getPasswordHash().getBytes(StandardCharsets.UTF_8));
        return validLength && same;
    }
    private String hash(String password,String salt) {
        PBEKeySpec spec=new PBEKeySpec(password.toCharArray(),Base64.getDecoder().decode(salt),600000,256);
        try { return Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded()); }
        catch(GeneralSecurityException ex) { throw new IllegalStateException("密码散列不可用",ex); }finally { spec.clearPassword(); }
    }
    private String random() { byte[] b=new byte[32];new SecureRandom().nextBytes(b);return Base64.getEncoder().encodeToString(b); }
    private void persist(Map<String,ConsoleAccount> values) { store.saveAccounts(values); }
    private static class Attempt { private long started;private int failures; }
    /** @author xiesong @date 2026-11-17 @description 带版本号的账号存储格式 */
    @Data
    public static class AccountStore { private int version=1;private Map<String,ConsoleAccount> accounts=new LinkedHashMap<>(); }
}
