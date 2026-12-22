package com.windsoft.shipyard.service;

import java.util.Arrays;
import java.util.Locale;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 归一化 Docker 服务端与本地镜像的架构并校验原生运行平台
 */
final class DockerRuntimePlatform {
    final String os;
    final String architecture;

    private DockerRuntimePlatform(String os, String architecture) {
        this.os = normalize(os);
        this.architecture = architecture(architecture);
    }

    static String architecture(String value) {
        String normalized = normalize(value);
        switch (normalized) {
            case "x86_64": case "x86-64": case "x64": return "amd64";
            case "aarch64": case "arm64/v8": return "arm64";
            default: return normalized;
        }
    }

    static DockerRuntimePlatform daemon(RuntimeCommandRunner runner) {
        RuntimeCommandRunner.Result result = runner.run(Arrays.asList("docker", "info", "--format", "{{.OSType}}/{{.Architecture}}"), null, 15);
        if (result.getExitCode() != 0) {
            throw new IllegalArgumentException("Docker 不可用，请检查服务和平台进程的 Docker 访问权限。\n" + result.getOutput());
        }
        return parse(result.getOutput());
    }

    static DockerRuntimePlatform parse(String value) {
        // Docker may append warnings to the merged command output.
        for (String line : value.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.matches("[A-Za-z0-9_-]+/[A-Za-z0-9_-]+(?:/v8)?")) {
                String[] fields = trimmed.split("/", 2);
                return new DockerRuntimePlatform(fields[0], fields[1]);
            }
        }
        throw new IllegalArgumentException("无法识别 Docker 服务端架构，请检查 Docker 连接");
    }

    boolean supported() { return "linux".equals(os) && ("arm64".equals(architecture) || "amd64".equals(architecture)); }
    String reference() { return os + "/" + architecture; }

    boolean matches(String imageOs, String imageArchitecture) {
        return os.equals(normalize(imageOs)) && architecture.equals(architecture(imageArchitecture));
    }

    static String armReference(String image) {
        if (image == null || !image.matches("[A-Za-z0-9][A-Za-z0-9._/:-]{0,240}") || image.endsWith(":")) {
            throw new IllegalArgumentException("ARM64 基础镜像需要使用镜像名和标签");
        }
        if (image.lastIndexOf(':') <= image.lastIndexOf('/')) image += ":latest";
        return image.endsWith("-arm64") ? image : image + "-arm64";
    }

    private static boolean validRuntimeLabels(String json) {
        try {
            com.fasterxml.jackson.databind.JsonNode labels = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            return labels != null && "2".equals(labels.path("io.pywork.runtime").asText())
                    && "0.13.7".equals(labels.path("io.pywork.uv.version").asText());
        } catch (java.io.IOException invalid) {
            return false;
        }
    }

    static NativeImage requireArmBuildImage(RuntimeCommandRunner runner, String image) {
        DockerRuntimePlatform daemon = daemon(runner);
        if (!daemon.supported()) throw new IllegalArgumentException("ARM64 依赖导出需要 Linux Docker");
        String reference = armReference(image);
        RuntimeCommandRunner.Result inspection = runner.run(Arrays.asList("docker", "image", "inspect", "--format",
                "{{.Id}} {{.Os}} {{.Architecture}} {{json .Config.Labels}}", reference), null, 30);
        if (inspection.getExitCode() == 0) {
            for (String line : inspection.getOutput().split("\\R")) {
                String[] fields = line.trim().split("\\s+", 4);
                if (fields.length == 4 && fields[0].matches("sha256:[a-f0-9]{64}") && "linux".equals(fields[1])
                        && "arm64".equals(architecture(fields[2])) && validRuntimeLabels(fields[3])) {
                    return new NativeImage(fields[0], "linux/arm64");
                }
            }
        }
        if ("arm64".equals(daemon.architecture)) return requireNativeImage(runner, image);
        throw new IllegalArgumentException("请在环境准备的 Python 基础镜像卡片导入 ARM64 产出镜像：" + reference);
    }

    static NativeImage requireBuildImage(RuntimeCommandRunner runner, String image, String platform) {
        if (platform == null) return requireNativeImage(runner, image);
        if ("linux/arm64".equals(platform)) return requireArmBuildImage(runner, image);
        if (!"linux/amd64".equals(platform)) throw new IllegalArgumentException("不支持的依赖导出架构");
        if (!daemon(runner).supported()) throw new IllegalArgumentException("X86 依赖导出需要 Linux Docker");
        return requireImage(runner, image, parse(platform), "X86 依赖导出需要 linux/amd64 镜像");
    }

    static NativeImage requireNativeImage(RuntimeCommandRunner runner, String image) {
        DockerRuntimePlatform target = daemon(runner);
        if (!target.supported()) throw new IllegalArgumentException("Python 运行环境需要 Linux ARM64 或 X86_64，当前 Docker 为 " + target.reference());
        return requireImage(runner, image, target, "当前 Docker 需要 " + target.reference());
    }

    private static NativeImage requireImage(RuntimeCommandRunner runner, String image, DockerRuntimePlatform target,
            String requirement) {
        RuntimeCommandRunner.Result result = runner.run(Arrays.asList("docker", "image", "inspect", "--format", "{{.Id}} {{.Os}} {{.Architecture}}", image), null, 30);
        if (result.getExitCode() == 0) {
            for (String line : result.getOutput().split("\\R")) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length != 3 || !fields[0].matches("sha256:[a-f0-9]{64}")) continue;
                if (!target.matches(fields[1], fields[2])) {
                    throw new IllegalArgumentException("运行镜像为 " + normalize(fields[1]) + "/" + architecture(fields[2])
                            + "，" + requirement + "。请导入同架构镜像后重试");
                }
                return new NativeImage(fields[0], target.reference());
            }
        }
        throw new IllegalArgumentException("运行镜像未加载或无法读取，请先导入适用于 " + target.reference() + " 的 Python 镜像");
    }

    private static String normalize(String value) { return value == null ? "" : value.trim().toLowerCase(Locale.ROOT); }

    static final class NativeImage {
        final String id;
        final String platform;
        NativeImage(String id, String platform) { this.id = id; this.platform = platform; }
    }
}
