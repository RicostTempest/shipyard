package com.windsoft.shipyard.controller.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.service.PlatformDirectoryMigration;
import java.io.IOException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * @author xiesong
 * @date 2026-12-02
 * @description 管理平台工作目录迁移及重启后的检查状态
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/platform-update/directory-migration")
public class PlatformDirectoryMigrationController {
    private final PlatformDirectoryMigration migration;

    /**
     * 查询最近的工作目录迁移及可用性。
     * @return 支持状态和最近任务
     * @throws IOException 任务文件无法读取
     */
    @GetMapping
    public JsonResult<JsonNode> status() throws IOException { return JsonResult.ok(migration.status()); }

    /**
     * 无需上传平台包，复制整套平台目录并在目标重新启动。
     * @param input 包含目标绝对目录的请求
     * @return 已受理的后台任务
     * @throws IOException 无法启动迁移进程
     */
    @PostMapping
    public JsonResult<JsonNode> start(@RequestBody Map<String, String> input) throws IOException {
        return JsonResult.ok(migration.start(input.get("target")));
    }
}
