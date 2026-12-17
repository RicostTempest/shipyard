package com.windsoft.shipyard.dto;

import lombok.Value;

import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 发布项目及归属服务标识
 */
@Value
public class DeploymentProjectVO {
    String code;
    String name;
    List<Long> serviceIds;
}
