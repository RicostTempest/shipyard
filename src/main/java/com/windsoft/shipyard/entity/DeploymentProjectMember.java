package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 服务与其所属发布项目的唯一关系
 */
@Data
@TableName("deployment_project_member")
public class DeploymentProjectMember {
    @TableId(type = IdType.INPUT)
    private Long configId;
    private Long projectId;
}
