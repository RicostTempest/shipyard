package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * @author xiesong
 * @date 2026-07-01
 * @description 部署命令实时输出事件
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DeploymentLogEvent {
    private String taskId;
    private String line;
    private long timestamp;
}
