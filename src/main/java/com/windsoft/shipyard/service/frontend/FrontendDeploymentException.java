package com.windsoft.shipyard.service.frontend;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 前端发布准备、切换或回滚失败异常
 */
public class FrontendDeploymentException extends RuntimeException {

    private final String userMessage;
    private final String detailMessage;

    /**
     * 创建前端发布异常。
     *
     * @param userMessage 面向使用者的错误信息
     */
    public FrontendDeploymentException(String userMessage) {
        this(userMessage, userMessage, null);
    }

    /**
     * 创建包含诊断信息的前端发布异常。
     *
     * @param userMessage 面向使用者的错误信息
     * @param detailMessage 用于部署日志的诊断信息
     */
    public FrontendDeploymentException(String userMessage, String detailMessage) {
        this(userMessage, detailMessage, null);
    }

    /**
     * 创建包含原始原因的前端发布异常。
     *
     * @param userMessage 面向使用者的错误信息
     * @param detailMessage 用于部署日志的诊断信息
     * @param cause 原始异常
     */
    public FrontendDeploymentException(String userMessage, String detailMessage, Throwable cause) {
        super(userMessage, cause);
        this.userMessage = userMessage;
        this.detailMessage = detailMessage == null || detailMessage.trim().isEmpty() ? userMessage : detailMessage;
    }

    /**
     * 获取面向使用者的错误信息。
     *
     * @return 可直接展示的错误信息
     */
    public String getUserMessage() {
        return userMessage;
    }

    /**
     * 获取用于诊断的错误信息。
     *
     * @return 部署日志诊断信息
     */
    public String getDetailMessage() {
        return detailMessage;
    }
}
