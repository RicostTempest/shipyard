package com.windsoft.shipyard.dto;

import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 按配置主键创建部署的请求
 */
@Data
public class DeploymentRequest {

    /** 上传制品主键。 */
    @NotNull(message = "制品ID不能为空")
    @Positive(message = "制品ID必须为正数")
    private Long fileId;

    /** 部署配置主键。 */
    @NotNull(message = "配置ID不能为空")
    @Positive(message = "配置ID必须为正数")
    private Long configId;

}
