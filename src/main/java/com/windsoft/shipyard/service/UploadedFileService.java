package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.windsoft.shipyard.entity.UploadedFile;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Optional;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 制品上传、保留数量与文件状态维护能力
 */
public interface UploadedFileService extends IService<UploadedFile> {
    /**
     * 查询有效上传制品。
     *
     * @return 按上传时间倒序排列的有效制品
     */
    List<UploadedFile> getAllFiles();
    /**
     * 查询文件列表使用的有效制品。
     *
     * @return 未删除的上传制品
     */
    List<UploadedFile> getCompletedFiles();
    /**
     * 查询最近匹配配置的上传制品。
     *
     * @param limit 最大记录数量
     * @return 最近匹配配置的有效制品
     */
    List<UploadedFile> getRecentFiles(int limit);
    /**
     * 查询指定配置最近的有效制品。
     *
     * @param configId 部署配置主键
     * @param limit 最大记录数量
     * @return 指定配置的有效制品
     */
    List<UploadedFile> getFilesByConfigId(Long configId, int limit);
    /**
     * 查询单个上传制品。
     *
     * @param id 上传制品主键
     * @return 可能存在的上传制品
     */
    Optional<UploadedFile> getFileById(Long id);

    /**
     * 按文件名自动匹配部署配置并保存上传文件。
     *
     * @param file 上传文件
     * @return 已保存的上传文件记录
     */
    UploadedFile saveFile(MultipartFile file);

    /**
     * 使用指定部署配置校验并保存上传文件。
     *
     * @param file 上传文件
     * @param configId 指定部署配置ID
     * @return 已保存的上传文件记录
     * @throws IllegalArgumentException 配置不存在或文件名不匹配时抛出
     */
    UploadedFile saveFile(MultipartFile file, Long configId);

    /**
     * 保存上传文件及其打包来源。
     *
     * @param file 上传文件
     * @param configId 部署配置 ID，可为空
     * @param gitBranch 打包分支，可为空
     * @param gitCommit 完整 Git 提交，可为空
     * @param buildSource 打包来源标记
     * @return 已保存的上传文件
     * @throws IllegalArgumentException 文件或打包来源校验失败
     */
    UploadedFile saveFile(MultipartFile file, Long configId, String gitBranch, String gitCommit, String buildSource);

    /**
     * 清理制品文件并更新删除状态。
     *
     * @param id 上传制品主键
     */
    void deleteFile(Long id);
    /**
     * 格式化文件字节数。
     *
     * @param size 文件大小，单位字节
     * @return 包含 B、KB 或 MB 单位的大小描述
     */
    String getFileSizeFormatted(long size);
}
