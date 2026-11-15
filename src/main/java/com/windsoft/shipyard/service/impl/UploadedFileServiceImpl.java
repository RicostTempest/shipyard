package com.windsoft.shipyard.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.UploadedFileService;
import com.windsoft.shipyard.service.frontend.FrontendDeploymentException;
import com.windsoft.shipyard.service.frontend.FrontendDeploymentService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FilenameUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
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

    /**
     * 创建上传文件服务。
     *
     * @param deployConfigService 部署配置服务
     * @param frontendDeploymentService 前端 ZIP 上传校验服务
     */
    public UploadedFileServiceImpl(DeployConfigService deployConfigService,
                                   FrontendDeploymentService frontendDeploymentService) {
        this.deployConfigService = deployConfigService;
        this.frontendDeploymentService = frontendDeploymentService;
    }

    @Value("${app.upload-dir}")
    private String uploadDir;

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
        Path filePath = null;
        try {
            String originalFileName = file.getOriginalFilename();
            if (originalFileName == null || originalFileName.trim().isEmpty()) {
                throw new IllegalArgumentException("无法识别上传文件名");
            }

            DeployConfig matchedConfig = resolveUploadConfig(originalFileName, configId);
            validateFrontendUploadName(originalFileName, matchedConfig);

            String dateDir = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
            Path uploadPath = Paths.get(uploadDir, dateDir);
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

            UploadedFile uploadedFile = new UploadedFile();
            uploadedFile.setName(originalFileName);
            uploadedFile.setSize(file.getSize());
            uploadedFile.setPath(filePath.toString());
            uploadedFile.setContentType(file.getContentType());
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
                throw new IllegalArgumentException("未匹配到可用的发布配置，上传已取消");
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
                .forEach(this::deleteFile);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteFile(Long id) {
        UploadedFile file = baseMapper.selectById(id);
        if (file == null || UploadedFile.FileStatus.isDeleted(file.getStatus())) {
            return;
        }

        try {
            Path filePath = Paths.get(file.getPath());
            Files.deleteIfExists(filePath);
        } catch (IOException e) {
            log.warn("Failed to delete stored file {}", file.getPath(), e);
        }

        file.setStatus(UploadedFile.FileStatus.DELETED.getValue());
        baseMapper.updateById(file);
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
