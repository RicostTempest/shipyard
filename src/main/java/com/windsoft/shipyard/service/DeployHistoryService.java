package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.windsoft.base.core.response.PageQuery;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.dto.ProjectReleaseState;

import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署执行、历史记录与分页查询能力
 */
public interface DeployHistoryService extends IService<DeployHistory> {
    /**
     * 查询当前可确认的项目版本基线及后续独立更新状态。
     * @return 有成功版本部署记录的项目状态
     */
    List<ProjectReleaseState> getProjectReleaseStates();
    /**
     * 通过数据库分页查询指定配置的部署历史。
     *
     * @param configId 部署配置主键
     * @param query 一基页码及单页数量
     * @return 完整分页结果
     * @throws IllegalArgumentException 分页参数无效时抛出
     */
    IPage<DeployHistory> getDeploymentPageByConfigId(Long configId, PageQuery query);

    /**
     * 查询全部部署历史。
     *
     * @return 按发布时间倒序的部署历史
     */
    List<DeployHistory> getAllDeployments();
    /**
     * 查询最近的部署历史。
     *
     * @param limit 最大记录数量
     * @return 最近的部署历史
     */
    List<DeployHistory> getRecentDeployments(int limit);
    /**
     * 查询指定配置最近的部署历史。
     *
     * @param configId 部署配置主键
     * @param limit 最大记录数量
     * @return 指定配置的部署历史
     */
    List<DeployHistory> getDeploymentsByConfigId(Long configId, int limit);
    /**
     * 统计指定配置的部署次数。
     *
     * @param configId 部署配置主键
     * @return 部署历史记录数
     */
    int countDeploymentsByConfigId(Long configId);
    /**
     * 查询单条部署历史。
     *
     * @param id 部署历史主键
     * @return 可能存在的部署历史
     */
    Optional<DeployHistory> getDeploymentById(Long id);
    /**
     * 同步发布指定制品并保存部署历史。
     *
     * @param fileId 上传制品主键
     * @param configId 部署配置主键
     * @return 部署执行结果
     */
    DeployHistory createDeployment(Long fileId, Long configId);
    /**
     * 同步发布制品并通知部署进度。
     *
     * @param fileId 上传制品主键
     * @param configId 部署配置主键
     * @param progressListener 进度百分比与业务提示监听器
     * @return 部署执行结果
     */
    DeployHistory createDeployment(Long fileId, Long configId, BiConsumer<Integer, String> progressListener);

    /**
     * 创建发布记录并实时回传命令输出。
     *
     * @param fileId 待发布文件ID
     * @param configId 发布配置ID
     * @param progressListener 发布进度监听器
     * @param outputListener 命令输出监听器
     * @return 发布记录
     */
    DeployHistory createDeployment(Long fileId,
                                   Long configId,
                                   BiConsumer<Integer, String> progressListener,
                                   Consumer<String> outputListener);

    /**
     * 执行携带客户端启动参数的发布，参数仅作用于本次任务。
     *
     * @param fileId 待发布文件ID
     * @param configId 发布配置ID
     * @param progressListener 发布进度监听器
     * @param outputListener 命令输出监听器
     * @param deploymentArgs 客户端已拼接的 sh 参数片段，允许为空
     * @return 发布记录
     */
    DeployHistory createDeployment(Long fileId, Long configId,
                                   BiConsumer<Integer, String> progressListener,
                                   Consumer<String> outputListener,
                                   String deploymentArgs);

    /**
     * 启动当前已确认的后端资源包，运行成功后不新增版本发布记录。
     * @param fileId 已确认的资源包主键
     * @param configId 项目配置主键
     * @param progressListener 启动进度监听器
     * @param outputListener 启动输出监听器
     * @throws RuntimeException 资源包不可读、项目配置不支持或启动失败时抛出
     */
    void launchCurrentArtifact(Long fileId, Long configId, BiConsumer<Integer, String> progressListener,
                               Consumer<String> outputListener);

    /**
     * 启动所选资源包并在成功后设为当前包。
     *
     * @param fileId 所选资源包主键
     * @param configId 服务配置主键
     * @param progressListener 进度监听器
     * @param outputListener 输出监听器
     * @throws RuntimeException 资源包或启动后的实例校验失败
     */
    void launchSelectedArtifact(Long fileId, Long configId, BiConsumer<Integer, String> progressListener,
                                Consumer<String> outputListener);

    /**
     * 删除指定部署历史。
     *
     * @param id 部署历史主键
     */
    void deleteDeployment(Long id);
}
