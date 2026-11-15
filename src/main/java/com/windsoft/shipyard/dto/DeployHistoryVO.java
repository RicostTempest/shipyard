package com.windsoft.shipyard.dto;

import java.time.LocalDateTime;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署历史响应与页面展示数据
 */
@Data
public class DeployHistoryVO {

    /** 部署历史主键。 */
    private Long id;

    /** 部署流水编码。 */
    private String deployId;

    /** 上传制品主键。 */
    private Long fileId;

    /** 部署配置主键。 */
    private Long configId;

    /** 发布文件名。 */
    private String fileName;

    /** 发布时间。 */
    private LocalDateTime deployTime;

    /** 部署生命周期状态。 */
    private String status;

    /** 失败原因。 */
    private String errorMessage;

    /** 部署命令输出内容。 */
    private String logPath;

    /** 格式化发布时间。 */
    private String deployTimeText;

    /** 部署状态说明。 */
    private String statusText;

    /** 结果原因摘要。 */
    private String reasonText;

    /** 制品状态。 */
    private String fileStatus;

    /** 制品中文状态说明。 */
    private String fileStatusText;

}
