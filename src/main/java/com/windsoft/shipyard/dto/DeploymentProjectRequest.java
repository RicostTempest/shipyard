package com.windsoft.shipyard.dto;

import lombok.Data;

import javax.validation.Valid;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Pattern;
import javax.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 批量创建项目服务及编排已有服务的写入请求
 */
@Data
public class DeploymentProjectRequest {
    @NotBlank
    @Pattern(regexp = "(?!\\d+$)[A-Za-z0-9][A-Za-z0-9._-]{0,63}", message = "项目编码格式无效")
    private String code;

    @NotBlank
    @Size(max = 100)
    private String name;

    @NotNull
    @Size(max = 100)
    private List<@NotNull Long> serviceIds = new ArrayList<>();

    @NotNull
    @Size(max = 100)
    private List<@NotNull @Valid DeployConfigRequest> newServices = new ArrayList<>();
}
