package com.windsoft.shipyard.dto;

import java.util.List;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Pattern;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署配置创建与修改请求
 */
@Data
public class DeployConfigRequest {

    /** 部署配置编码。 */
    @NotBlank(message = "配置编码不能为空")
    @Pattern(regexp = "(?!\\d+$)[A-Za-z0-9][A-Za-z0-9._-]{0,63}", message = "配置编码格式无效")
    private String code;

    /** 配置名称。 */
    @NotBlank(message = "配置名称不能为空")
    private String name;

    /** 制品文件名正则表达式。 */
    @NotBlank(message = "文件匹配规则不能为空")
    private String filePattern;

    /** 发布后执行的启动命令。 */
    private String command;

    /** 发布目标目录。 */
    @NotBlank(message = "部署路径不能为空")
    private String deployPath;

    /** 命令执行器 AUTO、CMD、POWERSHELL、BASH 或 DIRECT。 */
    @Pattern(regexp = "AUTO|CMD|POWERSHELL|BASH|DIRECT", message = "命令执行器无效")
    private String commandExecutor = "AUTO";

    /** 命令工作目录。 */
    private String workingDirectory;

    /** 发布类型 BACKEND 或 FRONTEND。 */
    @Pattern(regexp = "BACKEND|FRONTEND", message = "部署类型无效")
    private String deployType = "BACKEND";

    /** 前端发布时保留的服务器相对路径。 */
    private List<String> frontendPreservePaths;

}
