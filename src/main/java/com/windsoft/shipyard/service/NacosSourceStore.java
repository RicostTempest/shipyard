package com.windsoft.shipyard.service;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.NacosModels.SourceView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * @author xiesong
 * @date 2026-11-25
 * @description 将 Nacos 源及凭据加密保存到平台运行数据目录
 */
@Component
class NacosSourceStore {
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_SOURCES = 100;
    private static final long MAX_STORE_BYTES = 2 * 1024 * 1024;
    private static final TypeReference<LinkedHashMap<String, Source>> STORE_TYPE =
            new TypeReference<LinkedHashMap<String, Source>>() { };

    private final ObjectMapper mapper;
    private final Path dataFile;
    private final Path keyFile;
    private final SecureRandom random = new SecureRandom();

    NacosSourceStore(ObjectMapper mapper, @Value("${app.nacos.store:${user.dir}/db/nacos-sources.enc}") String path) {
        this.mapper = mapper;
        this.dataFile = Paths.get(path).toAbsolutePath().normalize();
        this.keyFile = dataFile.resolveSibling(dataFile.getFileName() + ".key");
    }

    synchronized Map<String, Source> read() {
        if (Files.notExists(dataFile)) {
            return Collections.emptyMap();
        }
        try {
            if (Files.size(dataFile) > MAX_STORE_BYTES) {
                throw new IOException("Nacos source store exceeds its size limit");
            }
            byte[] bytes = Files.readAllBytes(dataFile);
            if (bytes.length < NONCE_BYTES + TAG_BITS / 8) {
                throw new IOException("Invalid encrypted Nacos source store");
            }
            byte[] nonce = Arrays.copyOf(bytes, NONCE_BYTES);
            byte[] plaintext = cipher(Cipher.DECRYPT_MODE, nonce, false)
                    .doFinal(bytes, NONCE_BYTES, bytes.length - NONCE_BYTES);
            return mapper.readValue(plaintext, STORE_TYPE);
        } catch (IOException | GeneralSecurityException failure) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取 Nacos 源，请检查服务端存储与密钥");
        }
    }

    synchronized void save(Source source, boolean creating) {
        Map<String, Source> entries = new LinkedHashMap<>(read());
        if (creating && entries.size() >= MAX_SOURCES) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已达到 100 个 Nacos 源的上限");
        }
        if (!creating && !entries.containsKey(source.id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nacos 源已移除");
        }
        entries.put(source.id, source);
        write(entries);
    }

    synchronized void remove(String id) {
        Map<String, Source> entries = new LinkedHashMap<>(read());
        if (entries.remove(id) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nacos 源已移除");
        }
        write(entries);
    }

    private void write(Map<String, Source> entries) {
        try {
            Files.createDirectories(dataFile.getParent());
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, nonce, true).doFinal(mapper.writeValueAsBytes(entries));
            byte[] payload = Arrays.copyOf(nonce, nonce.length + ciphertext.length);
            System.arraycopy(ciphertext, 0, payload, nonce.length, ciphertext.length);
            replace(dataFile, payload);
        } catch (IOException | GeneralSecurityException failure) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法保存 Nacos 源，请检查服务端存储权限与密钥");
        }
    }

    private Cipher cipher(int mode, byte[] nonce, boolean createKey) throws IOException, GeneralSecurityException {
        if (createKey && Files.notExists(keyFile) && Files.notExists(dataFile)) {
            byte[] key = new byte[KEY_BYTES];
            random.nextBytes(key);
            replace(keyFile, key);
        }
        if (Files.size(keyFile) != KEY_BYTES) {
            throw new IOException("Invalid Nacos credential key");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(Files.readAllBytes(keyFile), "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        return cipher;
    }

    private void replace(Path target, byte[] data) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".nacos-", ".tmp");
        try {
            Files.write(temp, data);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException failure) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    static final class Source {
        String id;
        String name;
        String address;
        String username;
        String password;

        SourceView view() {
            return new SourceView(id, name, address, username);
        }
    }
}
