package com.windsoft.shipyard.dto;

import com.windsoft.shipyard.entity.UploadedFile;

import java.util.Locale;

/**
 * @author xiesong
 * @date 2026-12-08
 * @description 校验并写入资源包的打包来源
 */
public final class ArtifactBuildSource {
    public static final String WORKBENCH = "WORKBENCH";
    public static final String MANUAL = "MANUAL";

    private ArtifactBuildSource() {}

    /**
     * 将可选的来源信息写入上传记录。
     *
     * @param file 待保存的资源包
     * @param branch 打包时的 Git 分支
     * @param commit 打包时的完整 Git 提交
     * @param source 来源标记
     * @throws IllegalArgumentException 来源格式无效时抛出
     */
    public static void apply(UploadedFile file, String branch, String commit, String source) {
        String gitBranch = optional(branch);
        String gitCommit = optional(commit);
        if (gitBranch == null && gitCommit == null) return;
        if (gitBranch != null && (gitBranch.length() > 255
                || gitBranch.codePoints().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("打包分支不能超过 255 个字符或包含控制字符");
        }
        if (gitCommit != null && !gitCommit.matches("(?i)[0-9a-f]{40}|[0-9a-f]{64}")) {
            throw new IllegalArgumentException("打包提交必须是完整的 Git commit");
        }
        if (!WORKBENCH.equals(source) && !MANUAL.equals(source)) {
            throw new IllegalArgumentException("资源包的打包来源无效");
        }
        file.setGitBranch(gitBranch);
        file.setGitCommit(gitCommit == null ? null : gitCommit.toLowerCase(Locale.ROOT));
        file.setBuildSource(source);
    }

    private static String optional(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }
}
