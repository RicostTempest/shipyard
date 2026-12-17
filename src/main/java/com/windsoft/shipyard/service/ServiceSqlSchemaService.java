package com.windsoft.shipyard.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.windsoft.shipyard.dto.DatabaseModels.ConnectionView;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.BatchInput;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.BatchView;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.BindRequest;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.BindingView;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.ExecuteRequest;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.Progress;
import com.windsoft.shipyard.dto.ServiceSqlSchemaModels.Search;
import com.windsoft.shipyard.entity.ProjectSqlScript;
import com.windsoft.shipyard.entity.ServiceSqlSchemaBinding;
import com.windsoft.shipyard.exception.ResourceNotFoundException;
import com.windsoft.shipyard.mapper.ServiceSqlProgressQueryMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 管理服务 SQL 仓库的本地 Schema 关联和关联目标执行
 */
@Service
@RequiredArgsConstructor
public class ServiceSqlSchemaService {
    private final ServiceSqlSchemaBindingRecordService bindings;
    private final ProjectSqlScriptRecordService scriptRecords;
    private final ProjectSqlRepositoryService repository;
    private final DeployConfigService configs;
    private final DatabaseConnectionService connections;
    private final ServiceSqlProgressQueryMapper progressQuery;
    private final TransactionTemplate transaction;

    /**
     * 按 Schema 名称查询服务关联，附带各目标的脚本完成数。
     *
     * @param configId 服务配置主键
     * @param query 名称和分页参数
     * @return 含当前页执行进度的关联
     */
    public IPage<BindingView> page(Long configId, Search query) {
        configs.requireConfig(configId);
        String name = Objects.toString(query.getName(), "").trim();
        IPage<ServiceSqlSchemaBinding> page = bindings.lambdaQuery()
                .eq(ServiceSqlSchemaBinding::getConfigId, configId)
                .like(!name.isEmpty(), ServiceSqlSchemaBinding::getSchemaName, name)
                .orderByAsc(ServiceSqlSchemaBinding::getSchemaName, ServiceSqlSchemaBinding::getId)
                .page(query.toPage());
        if (page.getRecords().isEmpty()) {
            return page.convert(binding -> null);
        }

        Map<String, ConnectionView> sources = connections.list().stream()
                .collect(Collectors.toMap(ConnectionView::getId, Function.identity()));
        Map<Long, String> targetKeys = new HashMap<>();
        for (ServiceSqlSchemaBinding binding : page.getRecords()) {
            if (sources.containsKey(binding.getConnectionId())) {
                try {
                    targetKeys.put(binding.getId(), repository.target(
                            binding.getConnectionId(), binding.getDatabaseName(), binding.getSchemaName()));
                } catch (IllegalArgumentException unavailable) {
                    // 连接已变更或删除时保留关联，便于管理者识别和解除。
                }
            }
        }
        Collection<Progress> progress = targetKeys.isEmpty() ? Collections.emptyList()
                : progressQuery.countCompleted(configId, new HashSet<>(targetKeys.values()));
        Map<String, Long> completed = progress.stream()
                .collect(Collectors.toMap(Progress::getTargetKey, Progress::getCompleted));
        long total = scriptRecords.lambdaQuery().eq(ProjectSqlScript::getConfigId, configId).count();
        return page.convert(binding -> {
            ConnectionView source = sources.get(binding.getConnectionId());
            String key = targetKeys.get(binding.getId());
            return new BindingView(String.valueOf(binding.getId()), binding.getConnectionId(),
                    source == null ? "连接已删除" : source.getName(),
                    source == null ? "" : source.getHost() + ":" + source.getPort(),
                    binding.getDatabaseName(), binding.getSchemaName(), key, total, completed.getOrDefault(key, 0L));
        });
    }

    /**
     * 将同一连接和数据库下的可见 Schema 批量关联至服务，重复请求跳过已有关联。
     *
     * @param configId 服务配置主键
     * @param request 连接、数据库和选中的 Schema
     * @return 新增关联数
     * @throws IllegalArgumentException 目标连接或 Schema 无效
     * @throws IllegalStateException 持久化失败
     */
    public int bind(Long configId, BindRequest request) {
        configs.requireConfig(configId);
        String connectionId = request.getConnectionId();
        DatabaseConnectionService.Definition source = connections.definition(connectionId);
        String database = "POSTGRESQL".equals(source.getType())
                ? connections.targetDatabase(source, request.getDatabase()).getDatabase() : "";
        Set<String> requested = new LinkedHashSet<>(request.getSchemas());
        if (!new HashSet<>(connections.schemas(connectionId, database).getSchemas()).containsAll(requested)) {
            throw new IllegalArgumentException("部分 Schema 已不可用，请刷新列表后重新选择");
        }
        return Objects.requireNonNull(transaction.execute(status -> {
            configs.requireConfig(configId);
            Set<String> existing = bindings.lambdaQuery()
                    .eq(ServiceSqlSchemaBinding::getConfigId, configId)
                    .eq(ServiceSqlSchemaBinding::getConnectionId, connectionId)
                    .eq(ServiceSqlSchemaBinding::getDatabaseName, database)
                    .in(ServiceSqlSchemaBinding::getSchemaName, requested)
                    .list().stream().map(ServiceSqlSchemaBinding::getSchemaName).collect(Collectors.toSet());
            LocalDateTime now = LocalDateTime.now();
            List<ServiceSqlSchemaBinding> additions = new ArrayList<>();
            for (String schema : requested) {
                if (existing.contains(schema)) {
                    continue;
                }
                ServiceSqlSchemaBinding binding = new ServiceSqlSchemaBinding();
                binding.setConfigId(configId);
                binding.setConnectionId(connectionId);
                binding.setDatabaseName(database);
                binding.setSchemaName(schema);
                binding.setCreateTime(now);
                binding.setUpdateTime(now);
                additions.add(binding);
            }
            for (ServiceSqlSchemaBinding addition : additions) {
                if (!bindings.save(addition)) {
                    throw new IllegalStateException("Schema 关联保存失败");
                }
            }
            return additions.size();
        }));
    }

    /**
     * 批量解除当前服务的关联，台账仍按原目标和脚本摘要保存。
     *
     * @param configId 服务配置主键
     * @param ids 待解除的关联主键
     */
    @Transactional(rollbackFor = Exception.class)
    public void unbind(Long configId, List<Long> ids) {
        configs.requireConfig(configId);
        if (!ids.isEmpty()) {
            bindings.lambdaUpdate().eq(ServiceSqlSchemaBinding::getConfigId, configId)
                    .in(ServiceSqlSchemaBinding::getId, ids).remove();
        }
    }

    /**
     * 使用已关联目标提交当前服务的 SQL 脚本，复用已有台账和批次约束。
     *
     * @param configId 服务配置主键
     * @param bindingId 已关联 Schema 主键
     * @param request 确认过的脚本和目标指纹
     * @return 已登记的执行批次
     * @throws IOException 脚本无法读取
     * @throws ResourceNotFoundException 关联不属于当前服务或已解除
     * @throws IllegalArgumentException 目标已变化或批次参数无效
     */
    public BatchView execute(Long configId, Long bindingId, ExecuteRequest request) throws IOException {
        ServiceSqlSchemaBinding binding = bindings.lambdaQuery()
                .eq(ServiceSqlSchemaBinding::getConfigId, configId)
                .eq(ServiceSqlSchemaBinding::getId, bindingId).one();
        if (binding == null) {
            throw new ResourceNotFoundException("当前服务的 Schema 关联不存在");
        }
        BatchInput input = new BatchInput();
        input.setConnectionId(binding.getConnectionId());
        input.setDatabase(binding.getDatabaseName());
        input.setSchema(binding.getSchemaName());
        input.setScriptIds(request.getScriptIds());
        input.setExpectedHashes(request.getExpectedHashes());
        input.setConfirmed(request.isConfirmed());
        return repository.submit(configId, input, request.getTargetKey());
    }
}
