package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.FileManagerContent;
import com.windsoft.shipyard.dto.LogTailSnapshot;
import com.windsoft.shipyard.dto.FileManagerEntry;
import org.springframework.core.io.Resource;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-16
 * @description 服务器文件浏览、上传、下载和文本编辑能力
 */
public interface FileManagerService {

    /**
     * 在已有目录下创建文件或子目录。
     * @param directory 已有目录
     * @param name 单个合法名称
     * @param folder 是否创建目录
     * @return 创建后的条目
     * @throws IllegalArgumentException 路径无效、已存在或权限不足
     */
    FileManagerEntry create(String directory, String name, boolean folder);

    /**
     * 查询服务器根目录。
     *
     * @return 当前操作系统可用的根目录
     */
    List<FileManagerEntry> listRoots();

    /**
     * 查询目录下的文件和子目录。
     *
     * @param path 目录绝对路径，为空时使用默认根目录
     * @return 目录条目
     */
    List<FileManagerEntry> list(String path);

    /**
     * 读取 UTF-8 文本文件。
     *
     * @param path 文件绝对路径
     * @return 文本文件内容
     */
    FileManagerContent readText(String path);

    /**
     * 从文件末尾有界读取最多 100 行日志，不读取整个文件。
     * @param path 文件绝对路径
     * @return 日志快照与截断提示
     * @throws IllegalArgumentException 文件缺失、非普通文件或不可读时抛出
     */
    LogTailSnapshot tail(String path);

    /**
     * 保存 UTF-8 文本文件。
     *
     * @param path 文件绝对路径
     * @param content 文件内容
     */
    void writeText(String path, String content);

    /**
     * 上传文件到指定目录。
     *
     * @param directory 目标目录绝对路径
     * @param file 待上传文件
     * @return 新文件条目
     */
    FileManagerEntry upload(String directory, MultipartFile file);

    /**
     * 下载指定文件。
     *
     * @param path 文件绝对路径
     * @return 文件资源
     */
    Resource download(String path);

    /**
     * 重命名文件或目录。
     *
     * @param path 原路径
     * @param newName 新文件名
     * @return 重命名后的条目
     */
    FileManagerEntry rename(String path, String newName);

    /**
     * 删除文件或空目录。
     *
     * @param path 待删除路径
     */
    void delete(String path);
}
