package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ProcessMonitorRecord;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.StartRequest;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.Summary;
import com.windsoft.shipyard.dto.ProcessMonitorRecord.ProcessThread;
import com.windsoft.shipyard.service.ProcessMonitorService;
import com.windsoft.shipyard.service.SystemAccessService;
import java.util.List;
import javax.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 为服务器进程提供受权的监控启停与历史查询入口
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/system/process-monitors")
public class ProcessMonitorController {
    private static final String TOKEN = "X-System-Token";
    private final SystemAccessService access;
    private final ProcessMonitorService monitors;

    /**
     * 查询活动监控及历史记录。
     * @param token 兼容系统管理令牌
     * @return 监控记录摘要列表
     * @throws ResponseStatusException 系统管理访问校验失败
     */
    @GetMapping
    public JsonResult<List<Summary>> list(@RequestHeader(value = TOKEN, required = false) String token) {
        access.require(token);
        return JsonResult.ok(monitors.list());
    }

    /**
     * 读取监控指标和异常历史。
     * @param token 兼容系统管理令牌
     * @param id 监控记录标识
     * @return 单次监控详情
     * @throws ResponseStatusException 系统管理访问校验失败或记录不存在
     */
    @GetMapping("/{id}")
    public JsonResult<ProcessMonitorRecord> detail(@RequestHeader(value = TOKEN, required = false) String token,
            @PathVariable String id) {
        access.require(token);
        return JsonResult.ok(monitors.detail(id));
    }

    /**
     * 读取活动监控进程的当前线程列表。
     * @param token 兼容系统管理令牌
     * @param id 监控记录标识
     * @return 当前线程的名称、TID 和状态
     * @throws ResponseStatusException 系统管理访问校验失败、记录不存在或进程身份已改变
     */
    @GetMapping("/{id}/threads")
    public JsonResult<List<ProcessThread>> threads(@RequestHeader(value = TOKEN, required = false) String token,
            @PathVariable String id) {
        access.require(token);
        return JsonResult.ok(monitors.threads(id));
    }

    /**
     * 为指定进程实例开启监控。
     * @param token 兼容系统管理令牌
     * @param request 进程 PID 和进程创建身份
     * @return 活动监控摘要
     * @throws ResponseStatusException 系统管理访问校验失败或进程无法开启监控
     */
    @PostMapping
    public JsonResult<Summary> start(@RequestHeader(value = TOKEN, required = false) String token,
            @Valid @RequestBody StartRequest request) {
        access.require(token);
        return JsonResult.ok(monitors.start(request.getPid(), request.getIdentity()));
    }

    /**
     * 关闭指定监控并保留采样历史。
     * @param token 兼容系统管理令牌
     * @param id 监控记录标识
     * @return 结束后的监控摘要
     * @throws ResponseStatusException 系统管理访问校验失败或记录无法关闭
     */
    @PostMapping("/{id}/stop")
    public JsonResult<Summary> stop(@RequestHeader(value = TOKEN, required = false) String token,
            @PathVariable String id) {
        access.require(token);
        return JsonResult.ok(monitors.stop(id));
    }
}
