package com.windsoft.shipyard.dto;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 按配置编码创建前端部署的请求
 */
@Data
public class FrontendDeploymentRequest {

    /** 上传制品主键。 */
    @NotNull(message = "制品ID不能为空")
    @Positive(message = "制品ID必须为正数")
    private Long fileId;

    /** 人工可读的前端部署配置编码。 */
    @NotBlank(message = "部署配置编码不能为空")
    private String deployConfigCode;

}
