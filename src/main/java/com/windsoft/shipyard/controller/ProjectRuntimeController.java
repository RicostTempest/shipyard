package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ProjectRuntimeBindingRequest;
import com.windsoft.shipyard.dto.ProjectRuntimeStatus;
import com.windsoft.shipyard.service.ProjectRuntimeService;
import lombok.RequiredArgsConstructor;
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
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import javax.validation.Valid;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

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
     * 启动容器或执行单独的进程启动命令。
     * @param configId 项目配置 ID
     * @param token 运行管理令牌
     * @return 最新运行状态
     */
    @PostMapping("/start")
    public JsonResult<ProjectRuntimeStatus> start(@PathVariable Long configId,@RequestHeader(value=TOKEN_HEADER,required=false) String token) {
        checkToken(token);return JsonResult.ok(service.start(configId));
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
    private void checkToken(String token) {
        if (configuredToken==null || configuredToken.trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"运行管理尚未启用，请管理员设置 QUICK_DEPLOY_RUNTIME_TOKEN");
        }
        if (token==null || !MessageDigest.isEqual(configuredToken.getBytes(StandardCharsets.UTF_8),token.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"运行管理令牌无效");
        }
    }
}
