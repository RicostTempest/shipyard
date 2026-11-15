package com.windsoft.shipyard.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.base.core.response.JsonResult;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.autoconfigure.web.servlet.error.BasicErrorController;
import org.springframework.boot.web.servlet.error.ErrorAttributes;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import javax.servlet.RequestDispatcher;
import javax.servlet.http.HttpServletRequest;
import java.util.Map;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 框架错误分发入口的 v2 JSON 协议适配
 */
@Controller
@RequestMapping("${server.error.path:${error.path:/error}}")
public class ApiErrorController extends BasicErrorController {

    private static final String MANAGEMENT_API_PREFIX = "/api/v2/";

    private final ObjectMapper objectMapper;

    /**
     * 创建保留 Spring 默认错误处理的协议适配器。
     *
     * @param errorAttributes Spring 请求错误上下文
     * @param serverProperties 服务端错误页面设置
     * @param objectMapper 应用统一 JSON 序列化器
     */
    public ApiErrorController(ErrorAttributes errorAttributes, ServerProperties serverProperties, ObjectMapper objectMapper) {
        super(errorAttributes, serverProperties.getError());
        this.objectMapper = objectMapper;
    }

    /**
     * 为 v2 的未知资源与容器错误提供同样的 JSON 格式。
     *
     * @param request 错误分发请求
     * @return 框架要求的映射响应，v2 使用 JsonResult 序列化字段
     */
    @Override
    @RequestMapping
    public ResponseEntity<Map<String, Object>> error(HttpServletRequest request) {
        Object originalPath = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        if (originalPath == null || !originalPath.toString().startsWith(request.getContextPath() + MANAGEMENT_API_PREFIX)) {
            return super.error(request);
        }
        int status = getStatus(request).value();
        Map<String, Object> body = objectMapper.convertValue(
                JsonResult.fail(status, getStatus(request).getReasonPhrase()),
                new TypeReference<Map<String, Object>>() { });
        return ResponseEntity.status(status).body(body);
    }
}
