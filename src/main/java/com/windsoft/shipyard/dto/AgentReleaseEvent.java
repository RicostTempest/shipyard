package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * @author xiesong
 * @date 2026-08-13
 * @description 智能体发布任务通知事件
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentReleaseEvent {
    private String taskId;
    private Long fileId;
    private Long configId;
    private String fileName;
    private String source;
    private boolean platformUpdate;
    private long timestamp;
}
