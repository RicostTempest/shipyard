package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.service.WheelhouseIndex;
import com.windsoft.shipyard.service.WheelhouseTransfer;
import com.windsoft.shipyard.service.WheelBuildService;
import com.windsoft.shipyard.service.ConsoleAuthService;
import com.windsoft.shipyard.dto.ConsoleSession;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.io.*;
import java.util.*;
import javax.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/** 控制台仓库操作，沿用会话与 CSRF 校验，独立于对外 pip 入口。 */
@RestController
@RequestMapping("/api/v2/dependency-repository/wheels")
public class WheelhouseManagementController {
    private final WheelhouseIndex index;
    private final WheelhouseTransfer transfer;

    private final WheelBuildService builds;
    private final ConsoleAuthService auth;

    public WheelhouseManagementController(WheelhouseIndex index, WheelhouseTransfer transfer,
                                          WheelBuildService builds, ConsoleAuthService auth) {
        this.builds = builds;
        this.auth = auth;
        this.index = index;
        this.transfer = transfer;
    }

    private void requireAdmin(HttpServletRequest request) {
        ConsoleSession session = auth.current(request);
        if (!session.isAuthenticated() || !"admin".equals(session.getUsername()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可构建 Wheel");
    }

    @PostMapping("/build")
    public JsonResult<Map<String,String>> build(@RequestBody Map<String,String> item, HttpServletRequest request) {
        requireAdmin(request);
        return JsonResult.ok(builds.start(Objects.toString(item.get("fileName"), ""),
                Objects.toString(item.get("sha256"), ""), item.get("platform"), Boolean.parseBoolean(item.get("online"))));
    }

    @GetMapping("/build")
    public JsonResult<Map<String,String>> status(HttpServletRequest request) {
        requireAdmin(request);
        return JsonResult.ok(builds.status());
    }

    @GetMapping("/suggest")
    public JsonResult<List<String>> suggest(@RequestParam String name) throws IOException {
        return JsonResult.ok(index.suggest(name));
    }

    @GetMapping("/search")
    public JsonResult<List<Map<String, String>>> search(@RequestParam String name) throws IOException {
        return JsonResult.ok(index.search(name));
    }

    @GetMapping("/candidates")
    public JsonResult<Map<String, Object>> candidates(@RequestParam String name,
            @RequestParam(defaultValue = "") String version) throws IOException {
        return JsonResult.ok(index.candidates(name, version.trim()));
    }

    @PostMapping("/source")
    public JsonResult<Boolean> source(@RequestBody Map<String, String> item) throws IOException {
        index.collectSource(Objects.toString(item.get("fileName"), ""), Objects.toString(item.get("sha256"), ""));
        return JsonResult.ok(true);
    }

    @PostMapping("/pull")
    public JsonResult<Boolean> pull(@RequestBody Map<String, String> item) throws IOException {
        index.collect(Objects.toString(item.get("fileName"), ""), Objects.toString(item.get("sha256"), ""));
        return JsonResult.ok(true);
    }

    @PostMapping("/export")
    public void export(@RequestBody List<String> ids, HttpServletResponse response) throws IOException {
        response.setContentType("application/zip");
        response.setHeader("Content-Disposition", "attachment; filename=shipyard-wheels.zip");
        transfer.export(ids, response.getOutputStream());
    }

    @PostMapping("/import")
    public JsonResult<Integer> restore(@RequestParam("file") MultipartFile file) throws IOException {
        try (InputStream in = file.getInputStream()) { return JsonResult.ok(transfer.restore(in)); }
    }
}
