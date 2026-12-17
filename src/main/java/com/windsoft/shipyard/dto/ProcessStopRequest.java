package com.windsoft.shipyard.dto;

import lombok.Data;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.AssertTrue;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 带身份校验与明确确认的优雅进程停止请求
 */
@Data
public class ProcessStopRequest {
    @Min(2)
    private int pid;
    @NotBlank
    private String identity;
    @AssertTrue(message = "请确认停止进程")
    private boolean confirmed;
}
