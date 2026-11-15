package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ApiModelMapper;
import com.windsoft.shipyard.dto.DeployHistoryVO;
import com.windsoft.shipyard.dto.DeploymentRequest;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.dto.FrontendDeploymentRequest;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.exception.ResourceNotFoundException;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.DeploymentTaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.validation.Valid;
import java.util.List;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署执行、异步任务与部署历史接口
 */
@RestController
@RequestMapping("/api/v2")
@RequiredArgsConstructor
public class DeploymentController {

    private final DeployHistoryService historyService;
    private final DeploymentTaskService taskService;
    private final DeployConfigService configService;

    /**
     * 同步执行部署。
     *
     * @param request 上传制品与部署配置主键
     * @return HTTP 201 与部署历史
     */
    @PostMapping("/deploy")
    public ResponseEntity<JsonResult<DeployHistoryVO>> deploy(@Valid @RequestBody DeploymentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(JsonResult.ok(ApiModelMapper.history(
                historyService.createDeployment(request.getFileId(), request.getConfigId()))));
    }

    /**
     * 创建异步部署任务。
     *
     * @param request 上传制品与部署配置主键
     * @return HTTP 202 与可查询的异步任务
     */
    @PostMapping("/deploy/async")
    public ResponseEntity<JsonResult<DeploymentTaskStatus>> deployAsync(@Valid @RequestBody DeploymentRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(JsonResult.ok(taskService.startDeployment(request.getFileId(), request.getConfigId())));
    }

    /**
     * 按配置编码创建前端异步部署任务。
     *
     * @param request 上传制品主键与前端配置编码
     * @return HTTP 202 与可查询的异步任务
     */
    @PostMapping("/frontend/deploy/async")
    public ResponseEntity<JsonResult<DeploymentTaskStatus>> deployFrontend(
            @Valid @RequestBody FrontendDeploymentRequest request) {
        DeployConfig config = configService.requireFrontendConfig(request.getDeployConfigCode());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(JsonResult.ok(taskService.startDeployment(request.getFileId(), config.getId())));
    }

    /**
     * 查询异步任务的当前或最终状态。
     *
     * @param taskId 异步任务标识
     * @return 已存在任务的状态
     * @throws ResourceNotFoundException 任务不存在时抛出
     */
    @GetMapping("/deploy/tasks/{taskId}")
    public JsonResult<DeploymentTaskStatus> task(@PathVariable String taskId) {
        return JsonResult.ok(taskService.getTask(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("部署任务不存在")));
    }

    /**
     * 查询全部部署历史。
     *
     * @return 部署历史响应列表
     */
    @GetMapping("/deployments")
    public JsonResult<List<DeployHistoryVO>> history() {
        return JsonResult.ok(historyService.getAllDeployments().stream()
                .map(ApiModelMapper::history).collect(Collectors.toList()));
    }
}
