package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.DatabaseModels.*;
import com.windsoft.shipyard.dto.FileManagerEntry;
import com.windsoft.shipyard.service.DatabaseConnectionService;
import com.windsoft.shipyard.service.DatabaseExecutionService;
import java.util.*;
import com.windsoft.shipyard.service.ConsoleIdentity;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 受统一登录与 CSRF 保护的数据库连接和 SQL 执行接口
 */
@RestController
@RequestMapping("/api/v2/databases")
public class DatabaseController {
    private final DatabaseConnectionService connections;
    private final DatabaseExecutionService execution;
    /** 创建数据库接口。
     * @param connections 数据库连接配置服务
     * @param execution SQL 执行服务
     */
    public DatabaseController(DatabaseConnectionService connections, DatabaseExecutionService execution) { this.connections = connections; this.execution = execution; }
    /** 数据库执行器要求统一登录，显式禁用登录时也不向匿名开放。
     * @throws ResponseStatusException 当前请求未通过统一登录
     */
    @ModelAttribute
    public void requireLogin() { if (!ConsoleIdentity.signedIn()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "数据库管理需要登录控制台"); }
    /** 查询连接列表。
     * @return 不含密码的连接配置
     */
    @GetMapping
    public JsonResult<List<ConnectionView>> list() { return JsonResult.ok(connections.list()); }
    /** 新建连接。
     * @param input 连接配置
     * @return 新连接摘要
     */
    @PostMapping
    public JsonResult<ConnectionView> create(@RequestBody ConnectionInput input) { return JsonResult.ok(connections.save(null, input)); }
    /** 修改连接。
     * @param id 连接标识
     * @param input 连接配置
     * @return 更新后摘要
     */
    @PutMapping("/{id}")
    public JsonResult<ConnectionView> update(@PathVariable String id, @RequestBody ConnectionInput input) { return JsonResult.ok(connections.save(id, input)); }
    /** 删除连接配置。
     * @param id 连接标识
     * @return 空响应
     */
    @DeleteMapping("/{id}")
    public JsonResult<Void> delete(@PathVariable String id) { connections.delete(id); return JsonResult.ok(); }
    /** 测试新建连接，不保存密码。
     * @param input 输入连接
     * @return 数据库版本
     */
    @PostMapping("/test")
    public JsonResult<Map<String, String>> test(@RequestBody ConnectionInput input) { return JsonResult.ok(connections.test(null, input)); }
    /** 测试编辑中的连接，空密码沿用原值。
     * @param id 连接标识
     * @param input 输入连接
     * @return 数据库版本
     */
    @PostMapping("/{id}/test")
    public JsonResult<Map<String, String>> testExisting(@PathVariable String id, @RequestBody ConnectionInput input) { return JsonResult.ok(connections.test(id, input)); }
    /** 读取数据源可见的 Schema 与默认上下文。
     * @param id 已保存的数据源标识
     * @param database PostgreSQL 目标数据库，空值使用连接默认值
     * @return Schema 列表与默认选项
     */
    @GetMapping("/{id}/schemas")
    public JsonResult<SchemaView> schemas(@PathVariable String id, @RequestParam(required = false) String database) { return JsonResult.ok(connections.schemas(id, database)); }
    /** 查询 PostgreSQL 可连接数据库。
     * @param id 已保存的数据源标识
     * @return 数据库列表与默认数据库
     */
    @GetMapping("/{id}/databases")
    public JsonResult<DatabaseView> databases(@PathVariable String id) { return JsonResult.ok(connections.databases(id)); }
    /** 浏览当前服务器的 SQL 文件。
     * @param path 目录路径
     * @return 子目录与 SQL 文件
     */
    @GetMapping("/scripts")
    public JsonResult<List<FileManagerEntry>> scripts(@RequestParam(required = false) String path) { return JsonResult.ok(execution.browse(path)); }
    /** 预览服务器脚本及摘要。
     * @param path SQL 文件路径
     * @return 脚本快照
     */
    @GetMapping("/scripts/preview")
    public JsonResult<ScriptPreview> preview(@RequestParam String path) { return JsonResult.ok(execution.preview(path)); }
    /** 提交 SQL 批次，异步执行。
     * @param input 执行输入与确认标记
     * @return 执行任务
     */
    @PostMapping("/executions")
    public JsonResult<ExecutionView> execute(@RequestBody ExecuteInput input) { return JsonResult.ok(execution.submit(input)); }
    /** 查询 SQL 进度与结果。
     * @param id 任务标识
     * @return 执行状态
     */
    @GetMapping("/executions/{id}")
    public JsonResult<ExecutionView> status(@PathVariable String id) { return JsonResult.ok(execution.get(id)); }
    /** 请求取消执行。
     * @param id 任务标识
     * @return 取消请求状态
     */
    @PostMapping("/executions/{id}/cancel")
    public JsonResult<ExecutionView> cancel(@PathVariable String id) { return JsonResult.ok(execution.cancel(id)); }
}
