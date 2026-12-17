package com.windsoft.shipyard.service;

import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.mapper.DeployHistoryMapper;
import com.windsoft.shipyard.mapper.DeployConfigMapper;
import com.windsoft.shipyard.mapper.UploadedFileMapper;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 从成功部署记录恢复当前资源包并保护启动资源
 */
@Service
@RequiredArgsConstructor
public class RuntimeArtifactService {
    private final DeployHistoryMapper history;
    private final UploadedFileMapper files;
    private final DeployConfigMapper configs;

    /**
     * 读取项目最近成功运行的资源包及其上传记录。
     * @param configId 项目配置主键
     * @return 成功部署记录，未部署时返回 null
     */
    public DeployHistory current(Long configId) {
        DeployConfig config = configs.selectById(configId);
        if (config != null && config.getCurrentArtifactFileId() != null) {
            DeployHistory selection = new DeployHistory();
            selection.setConfigId(configId);
            selection.setFileId(config.getCurrentArtifactFileId());
            selection.setFile(files.selectById(selection.getFileId()));
            return selection;
        }
        DeployHistory current = history.findLatestSuccessful(configId);
        if (current != null) current.setFile(files.selectById(current.getFileId()));
        return current;
    }

    /**
     * 查找属于指定服务且仍可读取的资源。
     *
     * @param configId 服务主键
     * @return 按上传时间倒序排列的可选资源包
     */
    public List<UploadedFile> availableFor(Long configId) {
        return files.findByConfigIdOrderByUploadTimeDesc(configId, -1).stream()
                .filter(this::isAvailable)
                .collect(Collectors.toList());
    }

    /**
     * 核对资源包归属和文件状态。
     *
     * @param configId 服务主键
     * @param fileId 选中的资源包主键
     * @return 资源属于该服务且文件仍可读取
     */
    public boolean availableFor(Long configId, Long fileId) {
        UploadedFile file = files.selectById(fileId);
        return file != null && configId.equals(file.getConfigId()) && isAvailable(file);
    }

    /**
     * 检查当前记录引用的原始文件能否用于启动。
     * @param file 上传文件记录
     * @return 文件仍存在且可读取
     */
    public boolean isAvailable(UploadedFile file) {
        if (file == null || UploadedFile.FileStatus.isDeleted(file.getStatus()) || file.getPath() == null) return false;
        try {
            return Files.isRegularFile(Paths.get(file.getPath()), LinkOption.NOFOLLOW_LINKS)
                    && Files.isReadable(Paths.get(file.getPath()));
        } catch (InvalidPathException | SecurityException ex) {
            return false;
        }
    }

    /**
     * 检查当前正在使用或排队中的资源包是否必须保留。
     * @param fileId 上传文件主键
     * @return 是否受保留保护
     */
    public boolean isProtected(Long fileId) {
        return history.isProtectedArtifact(fileId);
    }
}
