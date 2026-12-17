package com.windsoft.shipyard.service;

import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 由发布包登记流程写入的制品来源标识
 */
public final class ReleaseArtifact {
    public static final String CONTENT_TYPE_PREFIX = "application/vnd.shipyard.release-artifact;version=";
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    private static final String DEPENDENCIES_PARAMETER = ";dependencies=";

    private ReleaseArtifact() { }

    /**
     * 生成由版本包导入流程写入的制品标记。
     * @param version 已校验的发布版本
     * @param dependencyMode 已校验的依赖模式，空值表示未声明包内依赖
     * @return 含版本和可选依赖模式的制品内容类型
     */
    public static String contentType(String version, String dependencyMode) {
        String marker = CONTENT_TYPE_PREFIX + version;
        return isBundleMode(dependencyMode) ? marker + DEPENDENCIES_PARAMETER + dependencyMode : marker;
    }

    /**
     * 解析服务器标记的发布版本。
     * @param contentType 制品登记的内容类型
     * @return 可确认的基线版本，无标记或标记不合法时返回 null
     */
    public static String version(String contentType) {
        if (contentType == null || !contentType.startsWith(CONTENT_TYPE_PREFIX)) return null;
        String version = contentType.substring(CONTENT_TYPE_PREFIX.length());
        int parameter = version.indexOf(DEPENDENCIES_PARAMETER);
        if (parameter >= 0) {
            if (!isBundleMode(version.substring(parameter + DEPENDENCIES_PARAMETER.length()))) return null;
            version = version.substring(0, parameter);
        }
        return VERSION.matcher(version).matches() ? version : null;
    }

    /**
     * 读取登记时绑定到此制品的包内依赖模式。
     * @param contentType 制品登记的内容类型
     * @return FULL 或 DELTA，普通制品和旧登记返回 null
     */
    public static String dependencyMode(String contentType) {
        if (version(contentType) == null) return null;
        int parameter = contentType.indexOf(DEPENDENCIES_PARAMETER);
        return parameter < 0 ? null : contentType.substring(parameter + DEPENDENCIES_PARAMETER.length());
    }

    private static boolean isBundleMode(String mode) {
        return "FULL".equals(mode) || "DELTA".equals(mode);
    }
}
