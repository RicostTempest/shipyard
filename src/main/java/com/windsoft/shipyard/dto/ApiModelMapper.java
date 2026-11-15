package com.windsoft.shipyard.dto;

import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import org.springframework.beans.BeanUtils;

import java.time.format.DateTimeFormatter;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 管理接口请求及响应模型转换
 */
public final class ApiModelMapper {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private ApiModelMapper() {
    }

    /**
     * 将配置请求转换为待保存实体。
     *
     * @param request 用户提交的配置字段
     * @return 尚未指定主键的配置实体
     */
    public static DeployConfig toConfig(DeployConfigRequest request) {
        DeployConfig config = new DeployConfig();
        BeanUtils.copyProperties(request, config);
        return config;
    }

    /**
     * 转换部署配置的对外字段。
     *
     * @param config 部署配置实体
     * @return 配置响应模型
     */
    public static DeployConfigVO config(DeployConfig config) {
        DeployConfigVO result = new DeployConfigVO();
        BeanUtils.copyProperties(config, result);
        return result;
    }

    /**
     * 转换上传制品并规范化展示字段。
     *
     * @param file 上传制品实体
     * @return 制品响应模型
     */
    public static UploadedFileVO file(UploadedFile file) {
        UploadedFileVO result = new UploadedFileVO();
        BeanUtils.copyProperties(file, result);
        result.setSize(file.getSize());
        result.setStatus(UploadedFile.FileStatus.normalizeDisplay(file.getStatus()));
        result.setUploadTimeText(file.getUploadTime() == null ? "" : TIME_FORMAT.format(file.getUploadTime()));
        return result;
    }

    /**
     * 转换已由服务补充展示数据的部署历史。
     *
     * @param history 部署历史及展示数据
     * @return 历史响应模型
     */
    public static DeployHistoryVO history(DeployHistory history) {
        DeployHistoryVO result = new DeployHistoryVO();
        BeanUtils.copyProperties(history, result);
        return result;
    }
}
