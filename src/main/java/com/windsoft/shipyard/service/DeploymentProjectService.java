package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.windsoft.shipyard.dto.ApiModelMapper;
import com.windsoft.shipyard.dto.DeployConfigRequest;
import com.windsoft.shipyard.dto.DeploymentProjectRequest;
import com.windsoft.shipyard.dto.DeploymentProjectVO;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeploymentProject;
import com.windsoft.shipyard.entity.DeploymentProjectMember;
import com.windsoft.shipyard.mapper.DeploymentProjectMapper;
import com.windsoft.shipyard.mapper.DeploymentProjectMemberMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-21
 * @description 项目、既有服务和批量新建服务的事务编排
 */
@Service
@RequiredArgsConstructor
public class DeploymentProjectService {
    private final DeploymentProjectMapper projects;
    private final DeploymentProjectMemberMapper members;
    private final DeployConfigService configs;

    /**
     * 查询项目及其成员服务。
     * @return 按编码排序的发布项目
     */
    public List<DeploymentProjectVO> list() {
        List<DeploymentProject> rows = projects.selectList(Wrappers.<DeploymentProject>lambdaQuery()
                .orderByAsc(DeploymentProject::getCode));
        Map<Long, List<Long>> serviceIds = members.selectList(Wrappers.<DeploymentProjectMember>lambdaQuery()
                        .orderByAsc(DeploymentProjectMember::getConfigId)).stream()
                .collect(Collectors.groupingBy(DeploymentProjectMember::getProjectId,
                        Collectors.mapping(DeploymentProjectMember::getConfigId, Collectors.toList())));
        return rows.stream().map(project -> new DeploymentProjectVO(project.getCode(), project.getName(),
                serviceIds.getOrDefault(project.getId(), Collections.emptyList()))).collect(Collectors.toList());
    }

    /**
     * 原子创建项目及其全部新服务和既有成员关系。
     * @param request 项目与服务配置
     * @return 已创建的项目和成员关系
     * @throws ResponseStatusException 项目编码重复或服务不可加入当前项目时抛出
     * @throws IllegalArgumentException 服务配置无效时抛出
     */
    @Transactional(rollbackFor = Exception.class)
    public DeploymentProjectVO create(DeploymentProjectRequest request) {
        if (findByCode(request.getCode()) != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "项目编码已存在");
        }
        DeploymentProject project = new DeploymentProject();
        project.setCode(request.getCode());
        project.setName(request.getName().trim());
        LocalDateTime now = LocalDateTime.now();
        project.setCreateTime(now);
        project.setUpdateTime(now);
        projects.insert(project);
        return saveMembers(project, request);
    }

    /**
     * 原子保存项目名称及成员列表，可同时创建新成员服务。
     * @param code 要编辑的项目编码
     * @param request 修改后的项目及服务配置
     * @return 修改后的项目和成员关系
     * @throws ResponseStatusException 项目不存在或服务不可加入当前项目时抛出
     * @throws IllegalArgumentException 修改项目编码或服务配置无效时抛出
     */
    @Transactional(rollbackFor = Exception.class)
    public DeploymentProjectVO update(String code, DeploymentProjectRequest request) {
        if (!code.equals(request.getCode())) {
            throw new IllegalArgumentException("项目编码保存后不能修改");
        }
        DeploymentProject project = findByCode(code);
        if (project == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "项目不存在");
        }
        project.setName(request.getName().trim());
        project.setUpdateTime(LocalDateTime.now());
        projects.updateById(project);
        return saveMembers(project, request);
    }

    private DeploymentProjectVO saveMembers(DeploymentProject project, DeploymentProjectRequest request) {
        Set<Long> requested = new LinkedHashSet<>(request.getServiceIds());
        if (requested.size() != request.getServiceIds().size()) {
            throw new IllegalArgumentException("同一服务只能选择一次");
        }
        for (Long id : requested) {
            DeployConfig config = configs.getConfigById(id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "服务不存在，ID 为 " + id));
            requireBusinessService(config.getCode());
            DeploymentProjectMember existing = members.selectById(id);
            if (existing != null && !project.getId().equals(existing.getProjectId())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "服务已属于其他项目：" + config.getName());
            }
        }
        for (DeployConfigRequest service : request.getNewServices()) {
            requireBusinessService(service.getCode());
            requested.add(configs.saveConfig(ApiModelMapper.toConfig(service)).getId());
        }

        List<DeploymentProjectMember> existing = members.selectList(Wrappers.<DeploymentProjectMember>lambdaQuery()
                .eq(DeploymentProjectMember::getProjectId, project.getId()));
        Set<Long> additions = new LinkedHashSet<>(requested);
        for (DeploymentProjectMember member : existing) {
            if (!additions.remove(member.getConfigId())) {
                members.deleteById(member.getConfigId());
            }
        }
        for (Long id : additions) {
            DeploymentProjectMember member = new DeploymentProjectMember();
            member.setConfigId(id);
            member.setProjectId(project.getId());
            members.insert(member);
        }
        return new DeploymentProjectVO(project.getCode(), project.getName(), new ArrayList<>(requested));
    }

    private DeploymentProject findByCode(String code) {
        return projects.selectOne(Wrappers.<DeploymentProject>lambdaQuery().eq(DeploymentProject::getCode, code));
    }

    private void requireBusinessService(String code) {
        if (PlatformUpdateSettingsService.CONFIG_CODE.equals(code)) {
            throw new IllegalArgumentException("平台更新配置不能加入发布项目");
        }
    }
}
