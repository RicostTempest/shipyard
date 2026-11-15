package com.windsoft.shipyard.exception;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署管理流程中引用的资源不存在
 */
public class ResourceNotFoundException extends RuntimeException {

    /**
     * 创建资源缺失异常。
     *
     * @param message 缺失资源的业务说明
     */
    public ResourceNotFoundException(String message) {
        super(message);
    }
}
