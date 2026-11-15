package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.exception.ResourceNotFoundException;
import com.windsoft.shipyard.service.impl.DeployHistoryServiceImpl.DeploymentExecutionException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description v2 管理接口的校验、业务和未知错误统一响应
 */
@Slf4j
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final String MANAGEMENT_API_PREFIX = "/api/v2/";

    /**
     * 按原 HTTP 错误状态生成统一 JSON 响应。
     *
     * @param exception 请求处理异常
     * @param request 原始 HTTP 请求
     * @return 统一错误响应及对应 HTTP 状态
     * @throws Exception 兼容入口的异常继续交给原 Spring 错误处理链
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<JsonResult<Void>> handle(Exception exception, HttpServletRequest request) throws Exception {
        if (!request.getRequestURI().startsWith(request.getContextPath() + MANAGEMENT_API_PREFIX)) {
            throw exception;
        }
        HttpStatus status = resolveStatus(exception);
        String message = resolveMessage(exception, status);
        if (status.is5xxServerError()) {
            log.error("Management request failed: method={}, path={}",
                    request.getMethod(), request.getRequestURI(), exception);
        }
        HttpHeaders headers = new HttpHeaders();
        if (exception instanceof ResponseStatusException) {
            headers.putAll(((ResponseStatusException) exception).getResponseHeaders());
        }
        if (exception instanceof HttpRequestMethodNotSupportedException) {
            headers.setAllow(((HttpRequestMethodNotSupportedException) exception).getSupportedHttpMethods());
        }
        if (exception instanceof HttpMediaTypeNotSupportedException) {
            headers.setAccept(((HttpMediaTypeNotSupportedException) exception).getSupportedMediaTypes());
        }
        return ResponseEntity.status(status).headers(headers).contentType(MediaType.APPLICATION_JSON)
                .body(JsonResult.fail(status.value(), message));
    }

    private HttpStatus resolveStatus(Exception exception) {
        if (exception instanceof ResponseStatusException) {
            return ((ResponseStatusException) exception).getStatus();
        }
        if (exception instanceof ResourceNotFoundException) {
            return HttpStatus.NOT_FOUND;
        }
        if (exception instanceof MaxUploadSizeExceededException) {
            return HttpStatus.PAYLOAD_TOO_LARGE;
        }
        if (exception instanceof HttpRequestMethodNotSupportedException) {
            return HttpStatus.METHOD_NOT_ALLOWED;
        }
        if (exception instanceof HttpMediaTypeNotSupportedException) {
            return HttpStatus.UNSUPPORTED_MEDIA_TYPE;
        }
        if (exception instanceof HttpMediaTypeNotAcceptableException) {
            return HttpStatus.NOT_ACCEPTABLE;
        }
        if (exception instanceof BindException || exception instanceof ServletRequestBindingException
                || exception instanceof MissingServletRequestPartException
                || exception instanceof HttpMessageNotReadableException || exception instanceof TypeMismatchException
                || exception instanceof IllegalArgumentException || exception instanceof DeploymentExecutionException) {
            return HttpStatus.BAD_REQUEST;
        }
        return HttpStatus.INTERNAL_SERVER_ERROR;
    }

    private String resolveMessage(Exception exception, HttpStatus status) {
        if (exception instanceof MethodArgumentNotValidException) {
            return ((MethodArgumentNotValidException) exception).getBindingResult().getAllErrors().get(0).getDefaultMessage();
        }
        if (exception instanceof HttpMessageNotReadableException || exception instanceof TypeMismatchException) {
            return "请求数据格式无效";
        }
        if (exception instanceof ResponseStatusException) {
            String reason = ((ResponseStatusException) exception).getReason();
            return reason == null ? status.getReasonPhrase() : reason;
        }
        if (exception instanceof DeploymentExecutionException) {
            return ((DeploymentExecutionException) exception).getUserMessage();
        }
        if (status.is5xxServerError()) {
            return "服务处理失败，请稍后重试";
        }
        return exception.getMessage() == null ? status.getReasonPhrase() : exception.getMessage();
    }
}
