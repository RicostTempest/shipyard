package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.service.PlatformUpdateSettingsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.validation.Valid;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 平台自身更新设置管理接口
 */
@RestController
@RequestMapping("/api/v2/platform-update/settings")
@RequiredArgsConstructor
public class PlatformUpdateController {

    private final PlatformUpdateSettingsService settingsService;

    /**
     * 获取平台包名称、上传位置与启动脚本。
     *
     * @return 当前设置与首次配置默认值
     */
    @GetMapping
    public JsonResult<PlatformUpdateSettings> get() {
        return JsonResult.ok(settingsService.getSettings());
    }

    /**
     * 校验并保存平台自身更新设置。
     *
     * @param settings 平台包名称、上传位置与启动脚本
     * @return 已生效的设置
     */
    @PutMapping
    public JsonResult<PlatformUpdateSettings> save(@Valid @RequestBody PlatformUpdateSettings settings) {
        return JsonResult.ok(settingsService.saveSettings(settings));
    }
}
