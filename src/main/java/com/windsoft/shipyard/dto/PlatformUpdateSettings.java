package com.windsoft.shipyard.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import lombok.Data;
import lombok.NoArgsConstructor;

import javax.validation.constraints.NotBlank;

/**
 * @author xiesong
 * @date 2026-08-13
 * @description 平台自身更新的简化配置
 */
@Data
@NoArgsConstructor
public class PlatformUpdateSettings {

    @NotBlank(message = "平台包名称不能为空")
    private String artifactName;

    @NotBlank(message = "上传位置不能为空")
    private String uploadDirectory;

    @JsonAlias("startupScript")
    @NotBlank(message = "启动命令不能为空")
    private String startupCommand;

    private boolean managed;
    private String workDirectory;
    private String mode;
    private Integer accessPort;
    private Integer servicePort;
    private String currentWorkDirectory;
    private String currentMode;
    private Integer currentAccessPort;
    private Integer currentServicePort;

    /**
     * 构造兼容旧版的三字段平台自更新配置。
     * @param artifactName 平台包文件名
     * @param uploadDirectory 制品暂存目录
     * @param startupCommand 自更新启动命令
     */
    public PlatformUpdateSettings(String artifactName, String uploadDirectory, String startupCommand) {
        this.artifactName = artifactName;
        this.uploadDirectory = uploadDirectory;
        this.startupCommand = startupCommand;
    }
}
