package com.windsoft.shipyard.service;

import com.windsoft.shipyard.entity.DeployConfig;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 校验客户端已拼接的启动参数与服务器命令占位符契约
 */
public final class DeploymentCommandArguments {

    private static final char NULL_CHARACTER = '\0';
    public static final String PLACEHOLDER = "{{DEPLOY_ARGS}}";
    private static final int MAX_LENGTH = 32768;

    private DeploymentCommandArguments() {
    }

    /**
     * 校验本次发布参数可以被指定命令接收，不修改持久化发布配置。
     *
     * @param config 服务器发布配置
     * @param deploymentArgs 客户端按 sh 语法生成的完整参数片段，允许为空
     * @throws IllegalArgumentException 参数过长、含空字符或命令未预留参数入口时抛出
     */
    public static void validate(DeployConfig config, String deploymentArgs) {
        validate(config,deploymentArgs,false);
    }

    /**
     * 校验本次参数是否可由服务器模板或已验证的内置脚本接收。
     * @param config 发布配置，平台自身更新始终禁止客户端参数
     * @param deploymentArgs 客户端生成的启动参数片段，可为空
     * @param managedScript 是否已选择并验证服务器内置脚本
     * @throws IllegalArgumentException 参数无效或无接收入口
     */
    public static void validate(DeployConfig config, String deploymentArgs, boolean managedScript) {
        String args = deploymentArgs == null ? "" : deploymentArgs;
        if (args.length() > MAX_LENGTH || args.indexOf(NULL_CHARACTER) >= 0) {
            throw new IllegalArgumentException("启动参数不能包含空字符，且长度不能超过32768个字符");
        }
        if (!args.trim().isEmpty()) {
            if (PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode())) {
                throw new IllegalArgumentException("平台自身更新不支持客户端启动参数");
            }
            if (!managedScript && (config.getCommand() == null || !config.getCommand().contains(PLACEHOLDER))) {
                throw new IllegalArgumentException("请在发布中心的启动命令中预留 " + PLACEHOLDER + " 参数入口");
            }
        }
    }
}
