package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ApiModelMapper;
import com.windsoft.shipyard.dto.UploadedFileVO;
import com.windsoft.shipyard.dto.ProjectRuntimeBindingRequest;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.dto.ProjectHealthCheckRequest;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import com.windsoft.shipyard.service.DeploymentTaskService;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import javax.validation.Valid;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 项目运行状态与启停管理，独立令牌未配置时拒绝访问
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/configs/{configId}/runtime")
public class ProjectRuntimeController {
    private static final String TOKEN_HEADER="X-Runtime-Token";
    private final ProjectRuntimeService service;
    private final DeploymentTaskService tasks;
    @Value("${app.runtime-management.token:}")
    private String configuredToken;

    /**
     * 读取绑定实例状态及健康探针。
     * @param configId 项目配置 ID
     * @param token 运行管理令牌
     * @return 实例和健康状态
     */
    @GetMapping
    public JsonResult<ProjectRuntimeStatus> status(@PathVariable Long configId,@RequestHeader(value=TOKEN_HEADER,required=false) String token) {
        checkToken(token);return JsonResult.ok(service.status(configId));
    }
    /**
     * 绑定或修改运行实例及独立启动命令。
     * @param configId 项目配置 ID
     * @param token 运行管理令牌
     * @param request 绑定参数
     * @return 实例状态
     */
    @PutMapping
    public JsonResult<ProjectRuntimeStatus> bind(@PathVariable Long configId,@RequestHeader(value=TOKEN_HEADER,required=false) String token,@Valid @RequestBody ProjectRuntimeBindingRequest request) {
        checkToken(token);return JsonResult.ok(service.bind(configId,request));
    }
    /**
     * 仅解除关联，不停止实例。
     * @param configId 项目配置 ID
     * @param token 运行管理令牌
     * @return 空成功响应
     */
    @DeleteMapping
    public JsonResult<Void> unbind(@PathVariable Long configId,@RequestHeader(value=TOKEN_HEADER,required=false) String token) {
        checkToken(token);service.unbind(configId);return JsonResult.ok();
    }
    /**
     * 优先使用当前资源包排队启动，兼容无发布记录的旧项目。
     * @param configId 项目配置 ID
     * @param token 运行管理令牌
     * @param fileId 可选的启动资源包主键
     * @return 最新运行状态，资源包启动时附带任务信息
     */
    @PostMapping("/start")
    public JsonResult<ProjectRuntimeStatus> start(@PathVariable Long configId,
            @RequestHeader(value=TOKEN_HEADER,required=false) String token,
            @RequestParam(required=false) Long fileId) {
        checkToken(token);
        ProjectRuntimeStatus current = service.status(configId);
        if (fileId != null) {
            current.setLaunchTask(tasks.startSelectedArtifact(configId, fileId));
            return JsonResult.ok(current);
        }
        if (current.getArtifactFileId() != null && !"RUNNING".equals(current.getState())) {
            current.setLaunchTask(tasks.startArtifactLaunch(configId, false));
            return JsonResult.ok(current);
        }
        return JsonResult.ok(service.start(configId));
    }

    /**
     * 列出服务的启动候选资源。
     *
     * @param configId 服务配置主键
     * @param token 运行管理令牌
     * @return 同服务下可读取的资源包
     */
    @GetMapping("/artifacts")
    public JsonResult<List<UploadedFileVO>> artifacts(@PathVariable Long configId,
            @RequestHeader(value=TOKEN_HEADER,required=false) String token) {
        checkToken(token);
        return JsonResult.ok(service.launchArtifacts(configId).stream()
                .map(ApiModelMapper::file).collect(Collectors.toList()));
    }

    /** 执行一条 Docker 启动命令并将新容器关联到服务。
     * @param configId 服务配置 ID
     * @param token 兼容运行管理令牌
     * @param request Docker 启动命令
     * @return 已关联的容器状态
     */
    @PostMapping("/docker-run")
    public JsonResult<ProjectRuntimeStatus> runDocker(@PathVariable Long configId,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token, @Valid @RequestBody DockerRunRequest request) {
        checkToken(token);
        return JsonResult.ok(service.runDocker(configId, request.getCommand()));
    }

    /** 单条 Docker CLI 启动请求。 */
    @Getter
    @Setter
    public static class DockerRunRequest {
        @NotBlank(message = "请输入 Docker 启动命令")
        @Size(max = 8192, message = "启动命令最多支持 8192 个字符")
        private String command;
    }
    /**
     * 重启已配置命令或使用当前资源包重新运行项目。
     * @param configId 项目配置 ID
     * @param token 兼容运行管理令牌
     * @return 实例状态或已提交的异步重启任务
     * @throws ResponseStatusException 无法读取当前资源包或无法安全替换实例
     */
    @PostMapping("/restart")
    public JsonResult<?> restart(@PathVariable Long configId,
            @RequestHeader(value=TOKEN_HEADER,required=false) String token) {
        checkToken(token);
        ProjectRuntimeStatus current = service.restartConfigured(configId);
        return current == null ? JsonResult.ok(tasks.startArtifactLaunch(configId, true)) : JsonResult.ok(current);
    }
    /**
     * 校验身份后请求停止当前绑定实例。
     * @param configId 项目配置 ID
     * @param token 运行管理令牌
     * @return 最新运行状态
     */
    @PostMapping("/stop")
    public JsonResult<ProjectRuntimeStatus> stop(@PathVariable Long configId,@RequestHeader(value=TOKEN_HEADER,required=false) String token) {
        checkToken(token);return JsonResult.ok(service.stop(configId));
    }
    /**
     * 独立保存业务健康检测配置，不变更运行目标或执行启停命令。
     * @param configId 项目配置 ID
     * @param token 兼容运行管理令牌，已登录用户使用统一会话
     * @param request 健康探针与日志文件设置
     * @return 当前实例与健康状态的标准响应
     */
    @PutMapping("/health")
    public JsonResult<ProjectRuntimeStatus> health(@PathVariable Long configId,
            @RequestHeader(value=TOKEN_HEADER,required=false) String token,
            @Valid @RequestBody ProjectHealthCheckRequest request) {
        checkToken(token); return JsonResult.ok(service.configureMonitoring(configId, request));
    }

    /**
     * 查询项目文件日志或容器日志末尾 100 行。
     * @param configId 项目主键
     * @param token 兼容运行管理令牌
     * @return 有界日志快照
     */
    @GetMapping("/logs")
    public JsonResult<com.windsoft.shipyard.dto.LogTailSnapshot> logs(@PathVariable Long configId,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        checkToken(token);
        return JsonResult.ok(service.logs(configId));
    }

    /**
     * 只读查询项目运行日志时间窗口，不能指定服务器路径或执行命令。
     * @param configId 云端项目配置主键
     * @param token 兼容运行管理令牌，登录会话优先
     * @param query 含偏移的起止时间及分页条件
     * @return 标准响应中的日志证据和覆盖范围
     */
    @PostMapping("/logs/query")
    public JsonResult<com.windsoft.shipyard.dto.ProjectLogPage> queryLogs(@PathVariable Long configId,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @Valid @RequestBody com.windsoft.shipyard.dto.ProjectLogQuery query) {
        checkToken(token);
        return JsonResult.ok(service.queryLogs(configId, query));
    }

    private void checkToken(String token) {
        if (com.windsoft.shipyard.service.ConsoleIdentity.signedIn()) { return; }
        if (configuredToken==null || configuredToken.trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"运行管理尚未启用，请管理员设置 QUICK_DEPLOY_RUNTIME_TOKEN");
        }
        if (token==null || !MessageDigest.isEqual(configuredToken.getBytes(StandardCharsets.UTF_8),token.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"运行管理令牌无效");
        }
    }
}
