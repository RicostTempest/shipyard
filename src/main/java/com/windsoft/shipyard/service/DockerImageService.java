package com.windsoft.shipyard.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 读取本机 Docker 镜像并按具体引用删除镜像
 */
@Service
@RequiredArgsConstructor
public class DockerImageService {
    private static final String IMAGE_ID = "sha256:[a-f0-9]{64}";
    private static final String REFERENCE = "[A-Za-z0-9][A-Za-z0-9._/:-]{0,254}";
    private final RuntimeCommandRunner runner;
    private final ObjectMapper mapper;
    private final PythonBaseImageService transfers;
    @org.springframework.beans.factory.annotation.Autowired
    private ImageArtifactStore artifacts;

    /** 读取 Docker daemon 提供的本地镜像和可确认的架构。
     * @return 每个镜像标签及未打标签镜像一行的列表
     * @throws ResponseStatusException Docker 或镜像列表不可用
     */
    public List<Image> list() {
        String output = docker(HttpStatus.SERVICE_UNAVAILABLE, "无法读取 Docker 镜像",
                "image", "ls", "--no-trunc", "--format", "{{json .}}");
        Map<String, Image> images = new LinkedHashMap<>();
        for (String line : output.split("\\R")) {
            if (line.trim().isEmpty()) continue;
            try {
                JsonNode row = mapper.readTree(line);
                String id = row.path("ID").asText();
                if (!id.matches(IMAGE_ID)) throw new IllegalStateException("Docker 返回了无效的镜像 ID");
                String repository = row.path("Repository").asText();
                String tag = row.path("Tag").asText();
                String reference = "<none>".equals(tag) || "<none>".equals(repository) ? id : repository + ":" + tag;
                images.putIfAbsent(reference, new Image(id, reference, repository, tag, row.path("Size").asText(), row.path("CreatedAt").asText()));
            } catch (JsonProcessingException | IllegalStateException ex) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法解析 Docker 镜像列表", ex);
            }
        }
        Map<String, String> platforms = imagePlatforms(images.values());
        for (Image image : images.values()) {
            String platform = platforms.get(image.id);
            if (platform != null) image.platforms = Collections.singletonList(platform);
            if ("linux/amd64".equals(platform)) {
                Image arm = images.get(image.reference + "-arm64");
                if (arm != null && "linux/arm64".equals(platforms.get(arm.id))) {
                    image.platforms = Arrays.asList("linux/amd64", "linux/arm64");
                }
            }
        }
        return new ArrayList<>(images.values());
    }

    /** 删除镜像引用，沿用 Docker 的镜像使用保护。
     * @param reference 选中的标签或完整镜像 ID
     * @param expectedId 列表中已确认的完整镜像 ID
     * @throws IllegalArgumentException 镜像引用无效
     * @throws ResponseStatusException 镜像已变化或 Docker 拒绝删除
     */
    public void remove(String reference, String expectedId) {
        if (reference == null || !reference.matches(REFERENCE) || expectedId == null || !expectedId.matches(IMAGE_ID)) {
            throw new IllegalArgumentException("请选择有效的镜像引用");
        }
        transfers.runImageMutation(() -> {
            String actualId = docker(HttpStatus.CONFLICT, "无法确认待删除镜像", "image", "inspect", "--format", "{{.Id}}", reference).trim();
            if (!expectedId.equals(actualId)) throw new ResponseStatusException(HttpStatus.CONFLICT, "镜像标签已变化，请刷新后重新确认");
            docker(HttpStatus.CONFLICT, "无法删除镜像", "image", "rm", "--no-prune", reference);
        });
    }

    /** 将本机镜像写入 Docker save 归档。
     * @param reference 服务启动命令中的本机镜像引用
     * @param target 临时归档路径
     * @throws ResponseStatusException 镜像不可用或导出失败
     * @throws IllegalArgumentException 镜像引用不能随归档迁移
     */
    public void saveForProject(String reference, Path target) {
        archiveReference(reference);
        transfers.runImageMutation(() -> transferArchive("save", "--output", target, withTag(reference)));
    }

    /** 加载已验证的项目镜像，核对目标引用。
     * @param reference 服务启动命令中的镜像引用
     * @param archive 已验证的归档
     * @throws ResponseStatusException Docker 加载失败或镜像不可用
     */
    public void loadForProject(String reference, Path archive) {
        transfers.runImageMutation(() -> {
            transferArchive("load", "--input", archive, null);
            docker(HttpStatus.CONFLICT, "归档加载后无法解析项目镜像", "image", "inspect", "--format", "{{.Id}}", reference);
            if (artifacts != null) {
                try { artifacts.captureExisting(withTag(reference)); }
                catch (IOException error) { throw new ResponseStatusException(HttpStatus.CONFLICT, "项目镜像已加载，归档入库失败", error); }
            }
        });
    }

    /** 核对 Docker save 清单中的镜像引用，避免导入包替换无关标签。
     * @param reference 项目启动命令中的镜像引用
     * @param archive 待校验的 Docker save 归档
     * @throws IOException TAR 或清单无法读取
     * @throws IllegalArgumentException 清单缺失或包含其他镜像标签
     */
    public void validateProjectArchive(String reference, Path archive) throws IOException {
        String expected = archiveReference(reference);
        JsonNode manifest = null;
        try (InputStream input = Files.newInputStream(archive); TarArchiveInputStream tar = new TarArchiveInputStream(input)) {
            for (TarArchiveEntry entry; (entry = tar.getNextTarEntry()) != null;) {
                if (!"manifest.json".equals(entry.getName())) continue;
                if (manifest != null || !entry.isFile() || entry.getSize() > 2 * 1024 * 1024) {
                    throw new IllegalArgumentException("镜像归档清单重复或无效");
                }
                manifest = mapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(org.apache.commons.compress.utils.IOUtils.toByteArray(tar));
            }
        }
        if (manifest == null || !manifest.isArray() || manifest.size() == 0) {
            throw new IllegalArgumentException("项目镜像归档缺少 Docker save 清单");
        }
        for (JsonNode entry : manifest) {
            JsonNode tags = entry.path("RepoTags");
            if (!tags.isArray() || tags.size() != 1 || !expected.equals(archiveReference(tags.get(0).asText()))) {
                throw new IllegalArgumentException("项目镜像归档应只包含配置中的标签：" + expected);
            }
        }
    }

    private String archiveReference(String reference) {
        if (reference == null || !reference.matches(REFERENCE) || reference.matches(IMAGE_ID) || reference.matches("[a-f0-9]{12,64}")) {
            throw new IllegalArgumentException("请为镜像选择仓库名和标签后生成版本 ZIP");
        }
        String canonical = reference.replaceFirst("^(?:index\\.)?docker\\.io/", "").replaceFirst("^library/", "");
        return withTag(canonical);
    }

    private String withTag(String reference) {
        return reference.lastIndexOf(':') > reference.lastIndexOf('/') ? reference : reference + ":latest";
    }

    private void transferArchive(String operation, String option, Path archive, String reference) {
        List<String> command = new ArrayList<>(Arrays.asList("docker", "image", operation, option, archive.toString()));
        if (reference != null) command.add(reference);
        RuntimeCommandRunner.Result result = runner.run(command, archive.getParent(), 300);
        if (result.getExitCode() != 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Docker 镜像" + (reference == null ? "导入" : "导出") + "失败，请检查本地镜像与 Docker 服务");
        }
    }

    private Map<String, String> imagePlatforms(Iterable<Image> images) {
        Set<String> unique = new LinkedHashSet<>();
        for (Image image : images) unique.add(image.id);
        List<String> ids = new ArrayList<>(unique);
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i += 100) {
            List<String> arguments = new ArrayList<>(Arrays.asList("image", "inspect", "--format", "{{.Id}} {{.Os}} {{.Architecture}}"));
            arguments.addAll(ids.subList(i, Math.min(i + 100, ids.size())));
            try {
                String output = docker(HttpStatus.SERVICE_UNAVAILABLE, "无法读取镜像架构", arguments.toArray(new String[0]));
                for (String line : output.split("\\R")) {
                    String[] fields = line.trim().split("\\s+");
                    if (fields.length == 3 && unique.contains(fields[0])) {
                        result.put(fields[0], fields[1] + "/" + DockerRuntimePlatform.architecture(fields[2]));
                    }
                }
            } catch (ResponseStatusException unavailable) {
                // Tags can change during inspection. Keep the list and leave these platforms unknown.
            }
        }
        return result;
    }

    private String docker(HttpStatus status, String failure, String... arguments) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(Arrays.asList(arguments));
        RuntimeCommandRunner.Result result;
        try { result = runner.run(command, null, 10); }
        catch (IllegalStateException ex) { throw new ResponseStatusException(status, failure + "，请检查 Docker 服务和访问权限", ex); }
        if (result.getExitCode() != 0) throw new ResponseStatusException(status, failure + "：" + result.getOutput().trim());
        return result.getOutput();
    }

    /** 本地 Docker 镜像列表行。 */
    @Getter
    @RequiredArgsConstructor
    public static class Image {
        private final String id;
        private final String reference;
        private final String repository;
        private final String tag;
        private final String size;
        private final String createdAt;
        private List<String> platforms = Collections.emptyList();
    }
}
