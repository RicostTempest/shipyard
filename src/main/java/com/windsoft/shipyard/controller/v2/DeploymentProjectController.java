package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.DeploymentProjectRequest;
import com.windsoft.shipyard.dto.DeploymentProjectVO;
import com.windsoft.shipyard.service.DeploymentProjectService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import javax.validation.Valid;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 发布项目建组、批量建服务及成员管理接口
 */
@RestController
@RequestMapping("/api/v2/deployment-projects")
@RequiredArgsConstructor
public class DeploymentProjectController {
    private final DeploymentProjectService projects;

    /**
     * 查询所有发布项目及其成员。
     * @return 项目列表
     */
    @GetMapping
    public JsonResult<List<DeploymentProjectVO>> list() {
        return JsonResult.ok(projects.list());
    }

    /**
     * 创建项目并关联已有服务、批量新建服务。
     * @param request 项目及成员配置
     * @return 创建成功的项目及成员
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public JsonResult<DeploymentProjectVO> create(@Valid @RequestBody DeploymentProjectRequest request) {
        return JsonResult.ok(projects.create(request));
    }

    /**
     * 保存项目名称及成员变更。
     * @param code 项目编码
     * @param request 目标项目及成员配置
     * @return 更新后的项目及成员
     */
    @PutMapping("/{code}")
    public JsonResult<DeploymentProjectVO> update(@PathVariable String code,
                                                  @Valid @RequestBody DeploymentProjectRequest request) {
        return JsonResult.ok(projects.update(code, request));
    }
}
