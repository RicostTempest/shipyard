package com.windsoft.shipyard.service;

import lombok.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * @author xiesong
 * @date 2026-12-02
 * @description 校验并暂存目标 Linux 架构的 DBX 离线安装文件
 */
@Service
public class DbxOfflinePackages {
    private static final String DBX_VERSION = "0.6.76";
    private static final String ORACLE_VERSION = "0.1.82";
    private static final long MAX_DBX_BYTES = 128L * 1024 * 1024;
    private static final long MAX_ORACLE_BYTES = 64L * 1024 * 1024;
    private final Path directory;
    private final Architecture architecture;

    /**
     * 解析本机离线包暂存目录和 Linux 架构。
     * @param environment 平台启动参数、上传目录及系统属性
     */
    public DbxOfflinePackages(Environment environment) {
        String os = environment.getProperty("os.name", "");
        String hostArchitecture = environment.getProperty("os.arch", "");
        architecture = "Linux".equalsIgnoreCase(os) ? Architecture.from(hostArchitecture) : null;
        String installation = environment.getProperty("SHIPYARD_INSTALL_DIR", "");
        directory = architecture == null || installation.isEmpty() ? null : Paths.get(
                environment.getRequiredProperty("app.upload-dir")).toAbsolutePath().normalize()
                .resolve("dbx-installation").resolve(DBX_VERSION + "-" + architecture.dbx);
    }

    /**
     * 查询宿主机支持的包名及各离线包已完成的暂存路径。
     * @return 暂存区状态
     */
    public synchronized State state() {
        if (directory == null) return new State(false, null, null, null, null, null);
        String dbxName = "DBX_" + DBX_VERSION + "_" + architecture.dbx + "-browser-static.tar.gz";
        String oracleName = "dbx-agent-oracle-" + ORACLE_VERSION + "-linux-" + architecture.oracle + ".tar.zst";
        Path dbx = stagedPath(dbxName);
        Path oracle = stagedPath(oracleName);
        return new State(true, architecture.dbx, dbxName, oracleName,
                Files.isRegularFile(dbx, LinkOption.NOFOLLOW_LINKS) ? dbx.toString() : null,
                Files.isRegularFile(oracle, LinkOption.NOFOLLOW_LINKS) ? oracle.toString() : null);
    }

    /**
     * 按宿主机架构校验并暂存上传的离线包。
     * @param dbx 浏览器版归档，首次上传必填
     * @param oracle 可选的 Oracle Agent 归档
     * @return 已暂存的离线包路径
     * @throws IOException 无法读取或暂存离线包
     * @throws IllegalArgumentException 当前启动方式或文件校验不符合安装要求
     */
    public synchronized State stage(MultipartFile dbx, MultipartFile oracle) throws IOException {
        if (directory == null) throw new IllegalArgumentException("请通过 Shipyard Linux 专用脚本启动后上传 DBX 离线包");
        State expected = state();
        if (dbx == null && (oracle == null || expected.getDbxPath() == null)) {
            throw new IllegalArgumentException("请先选择 DBX 浏览器版离线包");
        }
        Files.createDirectories(directory);
        Path browserTemp = null;
        Path oracleTemp = null;
        String browserName = null;
        String oracleName = null;
        try {
            if (dbx != null) {
                browserTemp = Files.createTempFile(directory, ".dbx-", ".upload");
                browserName = validate(dbx, browserTemp, expected.getDbxName(), architecture.dbxSha, architecture.dbxTarSha, MAX_DBX_BYTES);
            }
            if (oracle != null) {
                oracleTemp = Files.createTempFile(directory, ".oracle-", ".upload");
                oracleName = validate(oracle, oracleTemp, expected.getOracleName(), architecture.oracleSha, architecture.oracleTarSha, MAX_ORACLE_BYTES);
            }
            if (browserTemp != null) {
                publish(browserTemp, browserName, expected.getDbxName());
            }
            if (oracleTemp != null) {
                publish(oracleTemp, oracleName, expected.getOracleName());
            }
            return state();
        } finally {
            if (browserTemp != null) Files.deleteIfExists(browserTemp);
            if (oracleTemp != null) Files.deleteIfExists(oracleTemp);
        }
    }

    private String tarName(String compressedName) {
        return compressedName.substring(0, compressedName.lastIndexOf('.'));
    }

    private Path stagedPath(String compressedName) {
        Path compressed = directory.resolve(compressedName);
        return Files.isRegularFile(compressed, LinkOption.NOFOLLOW_LINKS)
                ? compressed : directory.resolve(tarName(compressedName));
    }

    private void publish(Path temporary, String name, String compressedName) throws IOException {
        Files.move(temporary, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        String previousName = name.equals(compressedName) ? tarName(compressedName) : compressedName;
        Files.deleteIfExists(directory.resolve(previousName));
    }

    private String validate(MultipartFile file, Path temporary, String expectedName, String expectedSha,
                            String tarSha, long maxBytes) throws IOException {
        if (file.isEmpty() || file.getSize() > maxBytes) {
            throw new IllegalArgumentException("离线包为空或超过 " + (maxBytes / 1024 / 1024) + " MiB，请选择 " + expectedName);
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前 Java 不支持 SHA-256", ex);
        }
        try (DigestInputStream input = new DigestInputStream(file.getInputStream(), digest)) {
            Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
        }
        StringBuilder actual = new StringBuilder(64);
        for (byte value : digest.digest()) actual.append(String.format("%02x", value & 0xff));
        if (expectedSha.contentEquals(actual)) return expectedName;
        if (tarSha.contentEquals(actual)) return tarName(expectedName);
        throw new IllegalArgumentException("SHA-256 校验失败，请检查版本和架构并上传 " + expectedName + " 或对应的 TAR 文件");
    }

    @Value
    public static class State {
        boolean supported;
        String architecture;
        String dbxName;
        String oracleName;
        String dbxPath;
        String oraclePath;
    }

    private enum Architecture {
        X64("x64", "x64", "5aa62f51f4ee72936b36617bc4ff916d478e2a7e76826406f9806490e3334f17",
                "757e8a8cd777f0f04176982f92d99458a13e4a59cf462e4431b184b39ed3660e",
                "d0a384749744bc2a56499a76cb42138abc2f820b100bdacb57a273a43c4f7b38",
                "2f001c804ec7be7886f8e15b7f789044ca7f599eea35242f6ca669894986ab4d"),
        ARM64("arm64", "aarch64", "fc3d8fa1a91879864e80b6172a8651593111b146ad43f348336818d42174ec75",
                "e0ba4eb03fdeb5568b31f1b8a41749edeab4a9f2864d65c5fa0e71d5177a9cbb",
                "c87e58cc7e9c7df55f0fe2d8739f14bb408d53ab0f6fc730aa2781ddb34a8117",
                "b92a00ee460343d8b42c6e710e1f5e01c2bd511edba5e66f976cbe3c19618a31");

        private final String dbx;
        private final String oracle;
        private final String dbxSha;
        private final String oracleSha;
        private final String dbxTarSha;
        private final String oracleTarSha;

        Architecture(String dbx, String oracle, String dbxSha, String oracleSha, String dbxTarSha, String oracleTarSha) {
            this.dbx = dbx;
            this.oracle = oracle;
            this.dbxSha = dbxSha;
            this.oracleSha = oracleSha;
            this.dbxTarSha = dbxTarSha;
            this.oracleTarSha = oracleTarSha;
        }

        private static Architecture from(String arch) {
            switch (arch) {
                case "amd64": case "x86_64": return X64;
                case "aarch64": case "arm64": return ARM64;
                default: return null;
            }
        }
    }
}
