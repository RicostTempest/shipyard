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
    /** 运行目标类型：CONTAINER 表示稳定容器名称，PROCESS 表示手动验证的进程。 */
    @NotBlank @Size(max = 16)
    private String type;
    /** 优先填写稳定容器名称；兼容已有容器 ID，并在验证后自动转换为名称；进程填写 PID。 */
    @NotBlank @Size(max = 128)
    private String runtimeId;
    @Size(max = 8192)
    private String startCommand;
    /** 兼容旧客户端；新界面使用独立健康设置接口，省略时保留已有检测地址。 */
    @Size(max = 2048)
    private String healthUrl;
}
