package com.windsoft.shipyard.dto;

import com.windsoft.base.core.response.PageQuery;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署历史分页请求，继承统一页码与页面大小约束
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class DeploymentHistoryPageRequest extends PageQuery {
}
