package com.windsoft.shipyard.controller.v2;

import com.windsoft.base.core.response.JsonResult;
import com.windsoft.shipyard.dto.ApiModelMapper;
import com.windsoft.shipyard.dto.DeployConfigRequest;
import com.windsoft.shipyard.dto.DeployConfigVO;
import com.windsoft.shipyard.dto.DeployHistoryVO;
import com.windsoft.shipyard.dto.DeploymentHistoryPageRequest;
import com.windsoft.shipyard.dto.PageVO;
import com.windsoft.shipyard.dto.PatternTestRequest;
import com.windsoft.shipyard.dto.PatternTestVO;
import com.windsoft.shipyard.dto.UploadedFileVO;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.UploadedFileService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.validation.Valid;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 部署配置管理、配置制品与部署历史查询接口
 */
@RestController
@RequestMapping("/api/v2")
@RequiredArgsConstructor
public class DeploymentConfigController {

    private final DeployConfigService configService;
    private final UploadedFileService fileService;
    private final DeployHistoryService historyService;

    /**
     * 查询全部部署配置。
     *
     * @return 配置响应列表
     */
    @GetMapping("/configs")
    public JsonResult<List<DeployConfigVO>> list() {
        return JsonResult.ok(configService.getAllConfigs().stream().map(ApiModelMapper::config).collect(Collectors.toList()));
    }

    /**
     * 查询单个部署配置。
     *
     * @param id 配置主键
     * @return 已存在配置的响应数据
     */
    @GetMapping("/configs/{id}")
    public JsonResult<DeployConfigVO> get(@PathVariable Long id) {
        return JsonResult.ok(ApiModelMapper.config(configService.requireConfig(id)));
    }

    /**
     * 解析前端配置编码。
     *
     * @param code 前端配置编码或兼容主键
     * @return 前端部署配置
     */
    @GetMapping("/frontend/configs/resolve/{code}")
    public JsonResult<DeployConfigVO> resolveFrontend(@PathVariable String code) {
        return JsonResult.ok(ApiModelMapper.config(configService.requireFrontendConfig(code)));
    }

    /**
     * 创建部署配置。
     *
     * @param request 待创建的配置字段
     * @return HTTP 201 与已保存配置
     */
    @PostMapping("/configs")
    public ResponseEntity<JsonResult<DeployConfigVO>> create(@Valid @RequestBody DeployConfigRequest request) {
        DeployConfig config = configService.saveConfig(ApiModelMapper.toConfig(request));
        return ResponseEntity.status(HttpStatus.CREATED).body(JsonResult.ok(ApiModelMapper.config(config)));
    }

    /**
     * 修改部署配置。
     *
     * @param id 待修改配置主键
     * @param request 配置字段
     * @return 修改后配置
     */
    @PutMapping("/configs/{id}")
    public JsonResult<DeployConfigVO> update(@PathVariable Long id, @Valid @RequestBody DeployConfigRequest request) {
        configService.requireConfig(id);
        DeployConfig config = ApiModelMapper.toConfig(request);
        config.setId(id);
        return JsonResult.ok(ApiModelMapper.config(configService.saveConfig(config)));
    }

    /**
     * 删除部署配置。
     *
     * @param id 待删除配置主键
     * @return 无数据成功响应
     */
    @DeleteMapping("/configs/{id}")
    public JsonResult<Void> delete(@PathVariable Long id) {
        configService.requireConfig(id);
        configService.deleteConfig(id);
        return JsonResult.ok();
    }

    /**
     * 查询配置最近五个有效制品。
     *
     * @param id 部署配置主键
     * @return 最近上传的制品列表
     */
    @GetMapping("/configs/{id}/files")
    public JsonResult<List<UploadedFileVO>> files(@PathVariable Long id) {
        configService.requireConfig(id);
        return JsonResult.ok(fileService.getFilesByConfigId(id, 5).stream()
                .map(ApiModelMapper::file).collect(Collectors.toList()));
    }

    /**
     * 分页查询配置的部署历史。
     *
     * @param id 部署配置主键
     * @param request 一基页码与每页数量
     * @return 记录与完整分页元数据
     */
    @PostMapping("/configs/{id}/deployments/page")
    public JsonResult<PageVO<DeployHistoryVO>> historyPage(@PathVariable Long id,
                                                         @Valid @RequestBody DeploymentHistoryPageRequest request) {
        configService.requireConfig(id);
        return JsonResult.ok(PageVO.from(historyService.getDeploymentPageByConfigId(id, request)
                .convert(ApiModelMapper::history)));
    }

    /**
     * 测试制品文件名与正则规则是否匹配。
     *
     * @param request 正则规则与待测试文件名
     * @return 匹配结果，无效规则返回不匹配
     */
    @PostMapping("/test-pattern")
    public JsonResult<PatternTestVO> testPattern(@Valid @RequestBody PatternTestRequest request) {
        PatternTestVO result = new PatternTestVO();
        try {
            result.setMatch(Pattern.compile(request.getPattern()).matcher(request.getFilename()).matches());
        } catch (PatternSyntaxException ex) {
            result.setMatch(false);
        }
        return JsonResult.ok(result);
    }
}
