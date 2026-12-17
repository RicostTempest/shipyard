package com.windsoft.shipyard.service.impl;

import com.windsoft.shipyard.dto.ArtifactBuildSource;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.ReleaseArtifact;
import com.windsoft.shipyard.service.RuntimeArtifactService;
import com.windsoft.shipyard.service.UploadedFileService;
import com.windsoft.shipyard.service.frontend.FrontendDeploymentException;
import com.windsoft.shipyard.service.frontend.FrontendDeploymentService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FilenameUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2025/11/13
 * @description 文件上传服务
 */
@Service
@Slf4j
public class UploadedFileServiceImpl extends ServiceImpl<UploadedFileMapper, UploadedFile> implements UploadedFileService {

    private static final String ZIP_EXTENSION = "zip";
    private static final int BYTES_PER_KILOBYTE = 1024;
    private static final int BYTES_PER_MEGABYTE = 1048576;

    private static final int MAX_HISTORY_FILES_PER_CONFIG = 5;

    private final DeployConfigService deployConfigService;
    private final FrontendDeploymentService frontendDeploymentService;
    private final com.windsoft.shipyard.service.ProjectResourceStorage projectResourceStorage;
    private final RuntimeArtifactService runtimeArtifacts;

    /**
     * 创建上传文件服务。
     *
     * @param deployConfigService 部署配置服务
     * @param frontendDeploymentService 前端 ZIP 上传校验服务
     * @param projectResourceStorage 项目资源目录与路径安全校验
     * @param runtimeArtifacts 当前运行及排队资源的保护检查
     */
    public UploadedFileServiceImpl(DeployConfigService deployConfigService,
                                   FrontendDeploymentService frontendDeploymentService,
                                   com.windsoft.shipyard.service.ProjectResourceStorage projectResourceStorage,
                                   RuntimeArtifactService runtimeArtifacts) {
        this.deployConfigService = deployConfigService;
        this.frontendDeploymentService = frontendDeploymentService;
        this.projectResourceStorage = projectResourceStorage;
        this.runtimeArtifacts = runtimeArtifacts;
    }

    @Override
    public List<UploadedFile> getAllFiles() {
        return baseMapper.findByStatusOrderByUploadTimeDesc();
    }

    @Override
    public List<UploadedFile> getCompletedFiles() {
        return baseMapper.findByStatusOrderByUploadTimeDesc();
    }

    @Override
    public List<UploadedFile> getRecentFiles(int limit) {
        return baseMapper.findRecentMatchedFiles(limit);
    }

    @Override
    public List<UploadedFile> getFilesByConfigId(Long configId, int limit) {
        return baseMapper.findByConfigIdOrderByUploadTimeDesc(configId, limit);
    }

    @Override
    public Optional<UploadedFile> getFileById(Long id) {
        return Optional.ofNullable(baseMapper.selectById(id));
    }

    /**
     * 按文件名自动匹配配置并保存上传文件。
     *
     * @param file 上传文件
     * @return 已保存的文件记录
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public UploadedFile saveFile(MultipartFile file) {
        return saveFile(file, null);
    }

    /**
     * 使用指定配置或文件名自动匹配方式保存上传文件。
     *
     * @param file 上传文件
     * @param configId 指定配置ID，未传时按文件名自动匹配
     * @return 已保存的上传文件记录
     * @throws IllegalArgumentException 配置、文件名或前端 ZIP 校验失败时抛出
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public UploadedFile saveFile(MultipartFile file, Long configId) {
        return saveFile(file, configId, null, null, null);
    }

    /**
     * 保存上传文件并关联打包来源。
     *
     * @param file 上传文件
     * @param configId 部署配置 ID，可按文件名自动匹配
     * @param gitBranch 打包分支，可为空
     * @param gitCommit 完整 Git 提交，可为空
     * @param buildSource 打包来源标记
     * @return 已保存的上传文件
     * @throws IllegalArgumentException 文件或打包来源校验失败
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public UploadedFile saveFile(MultipartFile file, Long configId, String gitBranch, String gitCommit, String buildSource) {
        UploadedFile uploadedFile = new UploadedFile();
        ArtifactBuildSource.apply(uploadedFile, gitBranch, gitCommit, buildSource);
        Path filePath = null;
        try {
            String originalFileName = file.getOriginalFilename();
            if (originalFileName == null || originalFileName.trim().isEmpty()) {
                throw new IllegalArgumentException("无法识别上传文件名");
            }

            DeployConfig matchedConfig = resolveUploadConfig(originalFileName, configId);
            if (DeployConfig.DeployType.DOCKER_COMMAND.getCode().equals(matchedConfig.getDeployType())) {
                throw new IllegalArgumentException("Docker 服务使用镜像，请从服务设置或镜像仓库导入");
            }
            validateFrontendUploadName(originalFileName, matchedConfig);

            Path uploadPath = projectResourceStorage.directory("artifact", matchedConfig.getCode());
            if (!Files.exists(uploadPath)) {
                Files.createDirectories(uploadPath);
            }

            String extension = FilenameUtils.getExtension(originalFileName);
            String uniqueFileName = UUID.randomUUID() + "." + extension;

            filePath = uploadPath.resolve(uniqueFileName);
            file.transferTo(new File(filePath.toString()));

            if (DeployConfig.DeployType.FRONTEND.getCode().equals(matchedConfig.getDeployType())) {
                frontendDeploymentService.validateArchiveForUpload(filePath);
            }

            uploadedFile.setName(originalFileName);
            uploadedFile.setSize(file.getSize());
            uploadedFile.setPath(filePath.toString());
            String contentType = file.getContentType();
            uploadedFile.setContentType(contentType != null && contentType.startsWith(ReleaseArtifact.CONTENT_TYPE_PREFIX)
                    ? "application/octet-stream" : contentType);
            uploadedFile.setConfigId(matchedConfig.getId());
            uploadedFile.setUploadTime(LocalDateTime.now());
            uploadedFile.setStatus(UploadedFile.FileStatus.UN_DEPLOYED.getValue());

            baseMapper.insert(uploadedFile);
            trimStoredFilesForConfig(matchedConfig.getId());
            return uploadedFile;
        } catch (IllegalArgumentException e) {
            deleteRejectedUpload(filePath);
            throw e;
        } catch (FrontendDeploymentException e) {
            deleteRejectedUpload(filePath);
            throw new IllegalArgumentException(e.getUserMessage(), e);
        } catch (IOException e) {
            deleteRejectedUpload(filePath);
            throw new RuntimeException("文件上传失败，请检查上传目录权限", e);
        }
    }

    private DeployConfig resolveUploadConfig(String originalFileName, Long configId) {
        if (configId == null) {
            DeployConfig matchedConfig = deployConfigService.findMatchingConfig(originalFileName);
            if (matchedConfig == null) {
                throw new IllegalArgumentException("未匹配到唯一的发布服务，上传已取消");
            }
            return matchedConfig;
        }

        DeployConfig configured = deployConfigService.getConfigById(configId)
                .orElseThrow(() -> new IllegalArgumentException("指定的发布配置不存在"));
        try {
            if (!Pattern.compile(configured.getFilePattern()).matcher(originalFileName).matches()) {
                throw new IllegalArgumentException("上传文件名与指定发布配置不匹配");
            }
        } catch (java.util.regex.PatternSyntaxException ex) {
            throw new IllegalArgumentException("指定发布配置的文件匹配规则无效", ex);
        }
        return configured;
    }

    private void validateFrontendUploadName(String originalFileName, DeployConfig config) {
        if (!DeployConfig.DeployType.FRONTEND.getCode().equals(config.getDeployType())) {
            return;
        }
        if (!ZIP_EXTENSION.equalsIgnoreCase(FilenameUtils.getExtension(originalFileName))) {
            throw new IllegalArgumentException("前端发布文件必须是 ZIP 格式");
        }
    }

    private void deleteRejectedUpload(Path filePath) {
        if (filePath == null) {
            return;
        }
        try {
            Files.deleteIfExists(filePath);
        } catch (IOException ex) {
            log.warn("Failed to delete rejected upload {}", filePath, ex);
        }
    }

    private void trimStoredFilesForConfig(Long configId) {
        List<UploadedFile> uploadedFiles = baseMapper.findAllByConfigIdOrderByUploadTimeDesc(configId);
        if (uploadedFiles.size() <= MAX_HISTORY_FILES_PER_CONFIG) {
            return;
        }

        uploadedFiles.stream()
                .sorted(Comparator.comparing(UploadedFile::getUploadTime).reversed())
                .skip(MAX_HISTORY_FILES_PER_CONFIG)
                .map(UploadedFile::getId)
                .forEach(this::deleteIfUnprotected);
    }

    /**
     * 清理未被当前运行版本和异步任务占用的资源文件。
     * @param id 上传文件主键
     * @throws ResponseStatusException 该资源仍用于项目启动或排队任务
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteFile(Long id) {
        if (!deleteIfUnprotected(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该资源包正用于服务启动或部署任务，暂时无法删除");
        }
    }

    private boolean deleteIfUnprotected(Long id) {
        UploadedFile file = baseMapper.selectById(id);
        if (file == null || UploadedFile.FileStatus.isDeleted(file.getStatus())) {
            return true;
        }
        if (runtimeArtifacts.isProtected(id)) return false;

        try {
            Path filePath = Paths.get(file.getPath());
            Files.deleteIfExists(filePath);
        } catch (IOException e) {
            log.warn("Failed to delete stored file {}", file.getPath(), e);
        }

        file.setStatus(UploadedFile.FileStatus.DELETED.getValue());
        baseMapper.updateById(file);
        return true;
    }

    @Override
    public String getFileSizeFormatted(long size) {
        if (size < BYTES_PER_KILOBYTE) {
            return size + " B";
        } else if (size < BYTES_PER_MEGABYTE) {
            return String.format("%.1f KB", size / 1024.0);
        } else {
            return String.format("%.1f MB", size / 1048576.0);
        }
    }
}
