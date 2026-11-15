package com.windsoft.base.core.response;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description HTTP JSON 统一响应，成功编码为零，失败编码对应 HTTP 状态
 */
@Getter
@AllArgsConstructor(access = lombok.AccessLevel.PRIVATE)
public class JsonResult<T> {

    private final int code;
    private final String message;
    private final T data;

    /**
     * 创建携带业务数据的成功响应。
     *
     * @param data 业务响应数据
     * @param <T> 数据类型
     * @return 编码为零的成功响应
     */
    public static <T> JsonResult<T> ok(T data) {
        return new JsonResult<>(0, "成功", data);
    }

    /**
     * 创建无业务数据的成功响应。
     *
     * @return 数据为空的成功响应
     */
    public static JsonResult<Void> ok() {
        return ok(null);
    }

    /**
     * 创建失败响应。
     *
     * @param code 对应的 HTTP 状态码
     * @param message 可向调用方展示的错误说明
     * @return 数据为空的失败响应
     */
    public static JsonResult<Void> fail(int code, String message) {
        return new JsonResult<>(code, message, null);
    }
}
