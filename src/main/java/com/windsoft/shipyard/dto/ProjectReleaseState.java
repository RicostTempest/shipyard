package com.windsoft.shipyard.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 项目成功运行的版本基线及基线后的独立包更新状态
 */
@Data
public class ProjectReleaseState {
    private Long configId;
    private String baselineVersion;
    private boolean independentUpdate;
    @JsonIgnore
    private String baselineContentType;
}
