package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.PlatformUpdateSettings;
import com.windsoft.shipyard.service.PlatformUpdateSettingsService;
import com.windsoft.shipyard.service.PlatformUpdateApplicationService;
import com.windsoft.shipyard.dto.DeploymentTaskStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;


/**
 * @author xiesong
 * @date 2026-11-15
 * @description 平台自身更新设置管理接口
 */
@RestController
@RequestMapping("/api/v2/platform-update")
@RequiredArgsConstructor
public class PlatformUpdateController {

    private final PlatformUpdateSettingsService settingsService;
    private final PlatformUpdateApplicationService application;
    private final com.windsoft.shipyard.service.PlatformUpdateMonitorService monitor;

    /**
     * 获取平台包名称、上传目录与启动命令。
     *
     * @return 当前设置与首次配置默认值
     */
    @GetMapping("/settings")
    public JsonResult<PlatformUpdateSettings> get() {
        return JsonResult.ok(settingsService.getSettings());
    }

    /**
     * 校验并保存平台自身更新设置。
     *
     * @param settings 平台包名称、上传目录与启动命令
     * @return 已生效的设置
     */
    @PutMapping("/settings")
    public JsonResult<PlatformUpdateSettings> save(@RequestBody PlatformUpdateSettings settings) {
        return JsonResult.ok(application.save(settings));
    }

    /** 查询首次启动识别结果。 @return 初次启动配置快照 */
    @GetMapping("/defaults")
    public JsonResult<PlatformUpdateSettings> defaults() { return JsonResult.ok(settingsService.getStartupDefaults()); }

    /** 查询平台更新是否被发布任务阻塞。 @return 更新准入状态 */
    @GetMapping("/status")
    public JsonResult<Map<String, Object>> status() { return JsonResult.ok(application.status()); }

    /** 上传平台 JAR 并发起空闲更新。
     * @param file 平台更新包 @return 发布任务及日志标识 @throws IOException 上传包读取失败
     */
    @PostMapping(value = "/upload", consumes = "multipart/form-data")
    public JsonResult<DeploymentTaskStatus> upload(@RequestParam MultipartFile file) throws IOException {
        return JsonResult.ok(application.upload(file));
    }
    /**
     * 查询平台更新记录及当前服务启动日期，不混入普通发布列表。
     * @return 平台更新进度、日期和历史摘要
     */
    @GetMapping("/activity")
    public JsonResult<Map<String, Object>> activity() { return JsonResult.ok(monitor.activity()); }

    /**
     * 查询平台更新记录的日志尾部。
     * @param recordId 平台更新记录标识
     * @return 最多 65536 字符的日志尾部
     * @throws com.windsoft.shipyard.exception.ResourceNotFoundException 记录不存在或属于其他业务
     */
    @GetMapping("/logs")
    public JsonResult<String> logs(@RequestParam String recordId) { return JsonResult.ok(monitor.logs(recordId)); }

    /**
     * 查询平台启动命令的独立输出。
     * @return 当前更新目录中启动日志的最近 64 KiB 内容
     * @throws IOException 日志无法读取时抛出
     */
    @GetMapping("/startup-log")
    public JsonResult<String> startupLog() throws IOException { return JsonResult.ok(monitor.startupLog()); }
}
