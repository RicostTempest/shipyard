package com.windsoft.shipyard.dto;

import lombok.Data;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 项目进程或容器绑定请求
 */
@Data
public class ProjectRuntimeBindingRequest {
    @NotBlank @Size(max = 16)
    private String type;
    @NotBlank @Size(max = 128)
    private String runtimeId;
    @Size(max = 8192)
    private String startCommand;
    @Size(max = 2048)
    private String healthUrl;
}
