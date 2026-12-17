package com.windsoft.shipyard.service;

import com.windsoft.shipyard.ShipyardApplication;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.system.ApplicationHome;
import org.springframework.stereotype.Component;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 读取当前运行平台和交付 JAR 内记录的版本及构建时间
 */
@Component
public class PlatformBuildInformation {
    private final ObjectProvider<BuildProperties> build;

    /** 创建版本信息读取器。
     * @param build 当前 JAR 声明的 Spring Boot 构建信息
     */
    public PlatformBuildInformation(ObjectProvider<BuildProperties> build) { this.build = build; }

    /** 查询当前进程的构建身份。
     * @return Maven 版本号、构建时间与是否可导出运行中的 JAR
     */
    public Map<String, Object> current() {
        BuildProperties properties = build.getIfAvailable();
        String manifestVersion = ShipyardApplication.class.getPackage().getImplementationVersion();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("version", properties == null ? manifestVersion : properties.getVersion());
        result.put("builtAt", properties == null || properties.getTime() == null ? null : properties.getTime().toString());
        result.put("jarExportable", runningJar() != null);
        result.put("startedAt", ManagementFactory.getRuntimeMXBean().getStartTime());
        return result;
    }

    /** 定位正在运行的可执行包。
     * @return 当前运行的 JAR 路径，源码运行时返回空值
     */
    public Path runningJar() {
        java.io.File source = new ApplicationHome(ShipyardApplication.class).getSource();
        if (source == null || !source.getName().endsWith(".jar")) return null;
        Path path = source.toPath();
        return Files.isRegularFile(path) ? path : null;
    }

    /** 读取待导入制品的构建身份。
     * @param path 已校验的 Shipyard JAR
     * @return 包内版本号和构建时间，历史制品可缺少构建时间
     * @throws IOException 制品不可读取
     */
    public Map<String, Object> read(Path path) throws IOException {
        try (JarFile jar = new JarFile(path.toFile())) {
            Properties properties = new Properties();
            JarEntry entry = jar.getJarEntry("BOOT-INF/classes/META-INF/build-info.properties");
            if (entry != null && entry.getSize() >= 0 && entry.getSize() <= 65536) {
                try (InputStream input = jar.getInputStream(entry)) { properties.load(input); }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("version", properties.getProperty("build.version", jar.getManifest().getMainAttributes().getValue("Implementation-Version")));
            result.put("builtAt", properties.getProperty("build.time"));
            return result;
        }
    }
}
