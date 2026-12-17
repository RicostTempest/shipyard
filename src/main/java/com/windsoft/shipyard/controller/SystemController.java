package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.HostMetrics;
import com.windsoft.shipyard.dto.SystemProcess;
import com.windsoft.shipyard.dto.ProcessStopRequest;
import com.windsoft.shipyard.dto.FirewallStatus;
import com.windsoft.shipyard.dto.FirewallRuleRequest;
import com.windsoft.shipyard.service.HostMonitorService;
import com.windsoft.shipyard.service.SystemAccessService;
import com.windsoft.shipyard.service.SystemProcessService;
import com.windsoft.shipyard.service.FirewallService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import javax.validation.Valid;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 概览主机监控及需独立鉴权的系统进程、防火墙接口
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/system")
public class SystemController {
    private static final String DELETE_CONFIRMATION_REQUIRED = "请确认删除规则";
    private final HostMonitorService monitor;
    private final SystemAccessService access;
    private final SystemProcessService processes;
    private final FirewallService firewall;

    /** @return 当前操作系统采样，首次速率为空 */
    @GetMapping("/overview")
    public JsonResult<HostMetrics> overview() { return JsonResult.ok(monitor.current()); }
    /** @return 最多一百八十个真实采样点 */
    @GetMapping("/metrics")
    public JsonResult<List<HostMetrics>> metrics() { return JsonResult.ok(monitor.history()); }
    /**
     * 查询只读磁盘设备、分区与挂载点快照，不执行设备命令。
     * @param token 系统管理令牌
     * @return 缓存中的真实主机磁盘快照
     */
    @GetMapping("/disks")
    public JsonResult<HostMetrics> disks(@RequestHeader(value="X-System-Token",required=false) String token) {
        access.require(token); return JsonResult.ok(monitor.current());
    }
    /**
     * 查询服务器进程。
     * @param token 系统管理令牌
     * @param search 搜索关键字
     * @param sort 排序方式
     * @return 真实进程快照
     */
    @GetMapping("/processes")
    public JsonResult<List<SystemProcess>> processes(@RequestHeader(value="X-System-Token",required=false) String token,@RequestParam(defaultValue="") String search,@RequestParam(defaultValue="memory") String sort) {
        access.require(token); return JsonResult.ok(processes.list(search,sort));
    }
    /**
     * 停止已确认且身份仍匹配的进程。
     * @param token 系统管理令牌
     * @param request 进程身份和确认标记
     * @return 空成功响应
     * @throws Exception 操作系统拒绝停止或身份失效
     */
    @PostMapping("/processes/stop")
    public JsonResult<Void> stop(@RequestHeader(value="X-System-Token",required=false) String token,@Valid @RequestBody ProcessStopRequest request) throws Exception {
        access.require(token); processes.stop(request); return JsonResult.ok();
    }
    /**
     * 查询防火墙状态。
     * @param token 系统管理令牌
     * @return 原生能力与规则
     */
    @GetMapping("/firewall")
    public JsonResult<FirewallStatus> firewall(@RequestHeader(value="X-System-Token",required=false) String token) { access.require(token); return JsonResult.ok(firewall.status()); }
    /**
     * 新增经确认的入站规则。
     * @param token 系统管理令牌
     * @param request 端口、来源与协议
     * @return 变更后的原生规则
     */
    @PostMapping("/firewall/rules")
    public JsonResult<FirewallStatus> addRule(@RequestHeader(value="X-System-Token",required=false) String token,@Valid @RequestBody FirewallRuleRequest request) { access.require(token); return JsonResult.ok(firewall.add(request)); }
    /**
     * 删除当前快照中的平台自有规则。
     * @param token 系统管理令牌
     * @param id 规则摘要
     * @param confirmed 是否明确确认
     * @return 变更后状态
     */
    @DeleteMapping("/firewall/rules/{id}")
    public JsonResult<FirewallStatus> deleteRule(@RequestHeader(value="X-System-Token",required=false) String token,@PathVariable String id,@RequestParam(defaultValue="false") boolean confirmed) {
        access.require(token); if (!confirmed) { throw new IllegalArgumentException(DELETE_CONFIRMATION_REQUIRED); } return JsonResult.ok(firewall.delete(id));
    }
}
