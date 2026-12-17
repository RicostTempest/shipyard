package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ApiModelMapper;
import com.windsoft.shipyard.dto.DeployHistoryVO;
import com.windsoft.shipyard.dto.DeploymentRequest;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import com.windsoft.shipyard.dto.DeploymentLogEvent;
import com.windsoft.shipyard.dto.FrontendDeploymentRequest;
import com.windsoft.shipyard.dto.ProjectReleaseState;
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
     * 查询各项目最近成功运行的版本基线。
     * @return 基线版本及之后是否成功部署过独立包
     */
    @GetMapping("/projects/release-state")
    public JsonResult<List<ProjectReleaseState>> projectReleaseStates() {
        return JsonResult.ok(historyService.getProjectReleaseStates());
    }

    /**
     * 同步执行部署。
     *
     * @param request 上传制品与部署配置主键
     * @return HTTP 201 与部署历史
     */
    @PostMapping("/deploy")
    public ResponseEntity<JsonResult<DeployHistoryVO>> deploy(@Valid @RequestBody DeploymentRequest request) {
        requireBusinessConfig(request.getConfigId());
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
        requireBusinessConfig(request.getConfigId());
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
     * 查询执行队列与近三十分钟结束的任务。
     * @return 全局部署队列
     */
    @GetMapping("/deploy/tasks")
    public JsonResult<List<DeploymentTaskStatus>> tasks() {
        return JsonResult.ok(taskService.recentTasks());
    }

    /**
     * 查询指定任务的实时或历史日志。
     * @param taskId 任务标识
     * @return 任务输出日志
     * @throws ResourceNotFoundException 任务不存在时抛出
     */
    @GetMapping("/deploy/tasks/{taskId}/logs")
    public JsonResult<List<DeploymentLogEvent>> logs(@PathVariable String taskId) {
        if (!taskService.exists(taskId)) {
            throw new ResourceNotFoundException("部署任务不存在");
        }
        requireBusinessTask(taskService.getTask(taskId).orElse(null));
        return JsonResult.ok(taskService.logs(taskId));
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
        DeploymentTaskStatus task = taskService.getTask(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("部署任务不存在"));
        requireBusinessTask(task);
        return JsonResult.ok(task);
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
    private void requireBusinessConfig(Long configId) {
        configService.getConfigById(configId).ifPresent(config -> {
            if (com.windsoft.shipyard.service.PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())) {
                throw new IllegalArgumentException("请在环境准备中执行平台更新");
            }
        });
    }

    private void requireBusinessTask(DeploymentTaskStatus task) {
        if (task == null) return;
        configService.getConfigById(task.getConfigId()).ifPresent(config -> {
            if (com.windsoft.shipyard.service.PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())) {
                throw new ResourceNotFoundException("部署任务不存在");
            }
        });
    }
}
