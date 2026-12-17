package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.PageVO;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.BatchView;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.BindRequest;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.BindingView;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.ExecuteRequest;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.Search;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.UnbindRequest;
import com.windsoft.shipyard.service.ServiceSqlSchemaService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.validation.Valid;
import java.io.IOException;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 服务 SQL 仓库的 Schema 关联分页、管理和批次入口
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/configs/{id}/sql-schema-bindings")
public class ServiceSqlSchemaController {
    private final ServiceSqlSchemaService schemas;

    /**
     * 按名称分页查询关联和完成进度。
     *
     * @param id 服务配置主键
     * @param query 名称及分页条件
     * @return 当前页 Schema 关联
     */
    @PostMapping("/page")
    public JsonResult<PageVO<BindingView>> page(@PathVariable Long id, @Valid @RequestBody Search query) {
        return JsonResult.ok(PageVO.from(schemas.page(id, query)));
    }

    /**
     * 批量关联同一数据源下选中的 Schema。
     *
     * @param id 服务配置主键
     * @param request 连接、数据库和 Schema 列表
     * @return 新增关联数
     * @throws IllegalArgumentException 目标不存在或不可见
     */
    @PostMapping
    public JsonResult<Integer> bind(@PathVariable Long id, @Valid @RequestBody BindRequest request) {
        return JsonResult.ok(schemas.bind(id, request));
    }

    /**
     * 批量解除该服务的 Schema 关联。
     *
     * @param id 服务配置主键
     * @param request 所选关联主键
     * @return 批量解除结果
     */
    @PostMapping("/unbind")
    public JsonResult<Void> unbind(@PathVariable Long id, @Valid @RequestBody UnbindRequest request) {
        schemas.unbind(id, request.getIds());
        return JsonResult.ok(null);
    }

    /**
     * 向选中的已关联 Schema 提交 SQL 执行批次。
     *
     * @param id 服务配置主键
     * @param bindingId Schema 关联主键
     * @param request 已确认的目标指纹和脚本列表
     * @return 批次初始状态
     * @throws IOException 脚本无法读取
     */
    @PostMapping("/{bindingId}/executions")
    public JsonResult<BatchView> execute(@PathVariable Long id, @PathVariable Long bindingId,
                                         @Valid @RequestBody ExecuteRequest request) throws IOException {
        return JsonResult.ok(schemas.execute(id, bindingId, request));
    }
}
