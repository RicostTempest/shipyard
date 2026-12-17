package com.windsoft.shipyard.controller;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.NacosModels.*;
import com.windsoft.shipyard.service.ConsoleIdentity;
import com.windsoft.shipyard.service.NacosConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-25
 * @description 控制台认证保护下的 Nacos 多源连接与配置发布接口
 */
@RestController
@RequestMapping("/api/v2/nacos/sources")
@RequiredArgsConstructor
public class NacosConfigController {
    private final NacosConfigService nacos;

    /**
     * 在认证关闭的部署中也拒绝匿名读取外部配置或使用已保存的连接。
     * @throws ResponseStatusException 当前请求没有控制台身份
     */
    @ModelAttribute
    public void requireLogin() {
        if (!ConsoleIdentity.signedIn()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Nacos 配置管理需要登录控制台");
        }
    }

    /** 查询可切换的源。
     * @return 不含凭据的连接列表
     */
    @GetMapping
    public JsonResult<List<SourceView>> list() {
        return JsonResult.ok(nacos.list());
    }

    /** 测试新连接。
     * @param input 未保存的连接输入
     * @return 可访问的命名空间
     */
    @PostMapping("/test")
    public JsonResult<List<Namespace>> test(@RequestBody SourceInput input) {
        return JsonResult.ok(nacos.test(null, input));
    }

    /** 测试编辑中的连接。
     * @param id 源标识
     * @param input 编辑中的连接输入
     * @return 可访问的命名空间
     */
    @PostMapping("/{id}/test")
    public JsonResult<List<Namespace>> testExisting(@PathVariable String id, @RequestBody SourceInput input) {
        return JsonResult.ok(nacos.test(id, input));
    }

    /** 保存新连接。
     * @param input 连接参数
     * @return 新建源摘要
     */
    @PostMapping
    public JsonResult<SourceView> create(@RequestBody SourceInput input) {
        return JsonResult.ok(nacos.save(null, input));
    }

    /** 更新已保存的连接。
     * @param id 源标识
     * @param input 连接参数
     * @return 更新后的源摘要
     */
    @PutMapping("/{id}")
    public JsonResult<SourceView> update(@PathVariable String id, @RequestBody SourceInput input) {
        return JsonResult.ok(nacos.save(id, input));
    }

    /** 移除连接记录。
     * @param id 源标识
     * @return 移除结果
     */
    @DeleteMapping("/{id}")
    public JsonResult<Void> remove(@PathVariable String id) {
        nacos.remove(id);
        return JsonResult.ok();
    }

    /** 查询源可访问的命名空间。
     * @param id 源标识
     * @return 命名空间列表
     */
    @GetMapping("/{id}/namespaces")
    public JsonResult<List<Namespace>> namespaces(@PathVariable String id) {
        return JsonResult.ok(nacos.namespaces(id));
    }

    /** 过滤和分页查询配置。
     * @param id 源标识
     * @param namespace 命名空间 ID
     * @param dataId Data ID 查询词
     * @param group Group 查询词
     * @param page 页码
     * @return 当前页配置摘要与结果总数
     */
    @GetMapping("/{id}/configs")
    public JsonResult<ConfigPage> configs(@PathVariable String id, @RequestParam(defaultValue = "") String namespace,
            @RequestParam(defaultValue = "") String dataId, @RequestParam(defaultValue = "") String group,
            @RequestParam(defaultValue = "1") int page) {
        return JsonResult.ok(nacos.configs(id, namespace, dataId, group, page));
    }

    /** 读取编辑器所需的配置正文与版本。
     * @param id 源标识
     * @param namespace 命名空间 ID
     * @param dataId 配置 Data ID
     * @param group 配置分组
     * @return 配置详情
     */
    @GetMapping("/{id}/config")
    public JsonResult<ConfigDetail> detail(@PathVariable String id, @RequestParam(defaultValue = "") String namespace,
            @RequestParam String dataId, @RequestParam String group) {
        return JsonResult.ok(nacos.detail(id, namespace, dataId, group));
    }

    /** 将新增或编辑后的配置发布到选定源。
     * @param id 源标识
     * @param input 配置正文、主键及编辑版本
     * @return Nacos 已确认发布的结果
     */
    @PostMapping("/{id}/configs")
    public JsonResult<Void> publish(@PathVariable String id, @RequestBody PublishInput input) {
        nacos.publish(id, input);
        return JsonResult.ok();
    }
}
