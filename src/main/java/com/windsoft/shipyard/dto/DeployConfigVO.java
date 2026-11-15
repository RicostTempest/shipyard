package com.windsoft.shipyard.dto;

import java.util.List;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署配置对外响应
 */
@Data
public class DeployConfigVO {

    /** 部署配置主键。 */
    private Long id;

    /** 部署配置编码。 */
    private String code;

    /** 配置名称。 */
    private String name;

    /** 制品文件名匹配规则。 */
    private String filePattern;

    /** 发布后执行的命令。 */
    private String command;

    /** 发布目标目录。 */
    private String deployPath;

    /** 命令执行器。 */
    private String commandExecutor;

    /** 命令工作目录。 */
    private String workingDirectory;

    /** BACKEND 或 FRONTEND。 */
    private String deployType;

    /** 服务器保护文件路径。 */
    private List<String> frontendPreservePaths;

}
