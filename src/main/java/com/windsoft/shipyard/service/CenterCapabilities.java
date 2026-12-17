package com.windsoft.shipyard.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import javax.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 发布中心角色及中心级维护能力状态
 */
@Slf4j
@Component
public class CenterCapabilities {
    private static final String SQLITE_URL_PREFIX = "jdbc:sqlite:";
    private static final String LOCKED = "locked";
    private static final String UNLOCKED = "unlocked";

    enum Role { FULL_CAPABILITY, RELEASE_EXECUTION }

    private final Role role;
    private final byte[] unlockKey;
    private final Path stateFile;
    private volatile boolean unlocked;

    /**
     * 读取中心角色、维护密钥和上次保存的状态。
     * @param role 中心默认角色
     * @param unlockKey 环境准备的维护密钥
     * @param databaseUrl SQLite 的 JDBC 地址，用于定位中心状态文件
     * @throws IllegalArgumentException 发布执行中心缺少维护密钥
     */
    public CenterCapabilities(@Value("${app.center.role:RELEASE_EXECUTION}") Role role,
            @Value("${app.center.unlock-key:admin}") String unlockKey,
            @Value("${spring.datasource.url}") String databaseUrl) {
        this.role = role;
        if (role == Role.RELEASE_EXECUTION && unlockKey.trim().isEmpty()) {
            throw new IllegalArgumentException("app.center.unlock-key 不能为空");
        }
        this.unlockKey = unlockKey.getBytes(StandardCharsets.UTF_8);
        this.stateFile = stateFile(databaseUrl);
        this.unlocked = role == Role.RELEASE_EXECUTION && readState();
    }

    /**
     * 读取中心配置的默认角色。
     * @return 中心角色编码
     */
    public String role() {
        return role.name();
    }

    /**
     * 判断本发布中心是否开放完整能力。
     * @return 全能力中心或已解锁的发布执行中心返回 true
     */
    public boolean hasFullAccess() {
        return role == Role.FULL_CAPABILITY || unlocked;
    }

    /**
     * 校验密钥并持久化本中心的维护状态。
     * @param request 当前管理请求
     * @param key 用户输入的维护密钥
     * @param enable true 表示解锁，false 表示锁定
     * @throws ResponseStatusException 密钥错误、请求入口不受支持、角色不允许锁定或状态保存失败
     */
    public synchronized void setUnlocked(HttpServletRequest request, String key, boolean enable) {
        if (role == Role.FULL_CAPABILITY) {
            if (enable) return;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "全能力中心由启动配置启用");
        }
        if (ConsoleLoginPersistenceService.isWorkbenchRequest(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在浏览器的环境准备页面切换维护状态");
        }
        if (key == null || !MessageDigest.isEqual(unlockKey, key.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "维护密钥错误");
        }
        try {
            writeState(enable);
            unlocked = enable;
        } catch (IOException ex) {
            log.error("Failed to persist center maintenance state at {}", stateFile, ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "保存中心维护状态失败", ex);
        }
    }

    private static Path stateFile(String databaseUrl) {
        Path database = Paths.get(databaseUrl.substring(SQLITE_URL_PREFIX.length())).toAbsolutePath().normalize();
        return database.resolveSibling(database.getFileName() + ".center-state");
    }

    private boolean readState() {
        try {
            String value = new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8).trim();
            if (UNLOCKED.equals(value)) return true;
            if (!LOCKED.equals(value)) log.warn("Invalid center maintenance state at {}", stateFile);
        } catch (NoSuchFileException ignored) {
            return false;
        } catch (IOException ex) {
            log.error("Failed to read center maintenance state at {}", stateFile, ex);
        }
        return false;
    }

    private void writeState(boolean enable) throws IOException {
        Path temporary = Files.createTempFile(stateFile.getParent(), ".center-state-", ".tmp");
        try {
            Files.write(temporary, (enable ? UNLOCKED : LOCKED).getBytes(StandardCharsets.UTF_8));
            Files.move(temporary, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
