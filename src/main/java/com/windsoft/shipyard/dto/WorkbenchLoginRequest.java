package com.windsoft.shipyard.dto;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import java.util.UUID;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 工作台账号登录及本机安装标识
 */
@Getter
@Setter
public class WorkbenchLoginRequest {
    @NotBlank
    @Size(max = 64)
    private String username;
    @NotBlank
    @Size(max = 128)
    private String password;
    @NotNull
    private UUID installationId;
}
