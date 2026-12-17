package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 关联多个独立服务的发布项目
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "deployment_project", autoResultMap = true)
public class DeploymentProject extends ConsolePersistentRecord {
    private String code;
    private String name;
}
