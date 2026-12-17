package com.windsoft.shipyard.dto;

import lombok.Data;
import javax.validation.constraints.Min;
import javax.validation.constraints.Max;
import javax.validation.constraints.Pattern;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.AssertTrue;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 单端口入站防火墙规则，仅接受枚举动作与合法源地址
 */
@Data
public class FirewallRuleRequest {
    @Min(1) @Max(65535)
    private int port;
    @NotBlank @Pattern(regexp = "tcp|udp")
    private String protocol;
    @NotBlank @Pattern(regexp = "allow|deny")
    private String action;
    @NotBlank
    private String source;
    @AssertTrue(message = "请确认变更防火墙规则")
    private boolean confirmed;
}
