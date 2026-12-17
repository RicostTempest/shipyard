package com.windsoft.shipyard.controller.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.service.ReleaseWorkspaceMigrationService;
import java.io.IOException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * @author xiesong
 * @date 2026-12-03
 * @description 管理员发布工作目录迁移与独立源目录清理入口
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/platform-update/workspace-migration")
public class ReleaseWorkspaceMigrationController {
    private final ReleaseWorkspaceMigrationService migration;

    /** @return 迁移记录 @throws IOException 无法读取记录 */
    @GetMapping
    public JsonResult<JsonNode> status() throws IOException { return JsonResult.ok(migration.status()); }

    /**
     * 发起发布目录迁移。
     * @param input runtime 与 target
     * @return 已受理任务
     * @throws IOException 无法准备任务
     */
    @PostMapping
    public JsonResult<JsonNode> start(@RequestBody Map<String, String> input) throws IOException {
        return JsonResult.ok(migration.start(input.get("runtime"), input.get("target")));
    }

    /**
     * 手动清理成功迁移记录的源目录。
     * @param input id 与用户确认的 source 完整路径
     * @return 清理结果
     * @throws IOException 无法确认或删除目录
     */
    @PostMapping("/cleanup")
    public JsonResult<JsonNode> cleanup(@RequestBody Map<String, String> input) throws IOException {
        return JsonResult.ok(migration.cleanup(input.get("id"), input.get("source")));
    }
}
