package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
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
@AllArgsConstructor
public class PlatformUpdateSettings {

    @NotBlank(message = "平台包名称不能为空")
    private String artifactName;

    @NotBlank(message = "上传位置不能为空")
    private String uploadDirectory;

    @NotBlank(message = "启动脚本不能为空")
    private String startupScript;
}
