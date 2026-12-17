package com.windsoft.shipyard.dto;

import com.windsoft.shipyard.entity.ProjectSqlScript;
import com.windsoft.shipyard.entity.ProjectSqlExecution;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目脚本批次、版本打包清单及导入结果契约
 */
public final class ProjectDeliveryModels {
    private ProjectDeliveryModels() { }
    /** 仓库列表不携带 SQL 正文。 */
    @Data
    public static class ScriptView {
        private ProjectSqlScript script;
        private String state = "NOT_EXECUTED";
        private ProjectSqlExecution lastExecution;
        private boolean executed;
    }
    /** 批量执行必须确认，默认跳过相同目标已成功的不可变脚本。 */
    @Data
    public static class BatchInput {
        private List<Long> scriptIds = new ArrayList<>();
        private Map<Long, String> expectedHashes;
        private String connectionId, database, schema;
        private boolean confirmed, allowRepeat;
    }
    /** 持久化逐脚本批次结果。 */
    @Data
    public static class BatchView {
        private String id, state;
        private List<ProjectSqlExecution> executions = new ArrayList<>();
    }
    /** 显式选择本项目资源创建版本。 */
    @Data
    public static class ReleaseInput {
        private String version;
        private List<Long> artifactIds = new ArrayList<>();
    }
    /** 版本 ZIP 内的单个不可变文件。 */
    @Data
    public static class BundleFile {
        private String name, entry, sha256;
        /** 可选原始业务制品摘要，区分依赖封装方式而不混淆业务版本。 */
        private String sourceSha256;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private String gitBranch, gitCommit, buildSource;
        private long size;
    }
    /** 版本 ZIP 格式清单，不包含数据库连接或执行历史。 */
    @Data
    public static class Manifest {
        private String format = "shipyard-release", code, releaseVersion, projectSha256;
        private int version = 1;
        private List<BundleFile> artifacts = new ArrayList<>(), scripts = new ArrayList<>();
        /** 可选依赖模式、运行环境及基线摘要；旧版本包保持兼容。 */
        private com.fasterxml.jackson.databind.JsonNode dependencies;
        /** Docker 服务的镜像归档及完整性信息。 */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private BundleFile dockerImage;
    }
    /** 导入时按目标平台根目录替换的非敏感路径字段。 */
    @Data
    public static class WorkspacePathChange {
        private String field, label, from, to;
    }
    /** 工作台确认前展示的目标配置和版本差异，敏感值保持脱敏。 */
    @Data
    public static class ImportPreview {
        private String ticket, code, name, releaseVersion, deployPath, workingDirectory, deployType;
        private Long configId;
        private String imageReference;
        private List<WorkspacePathChange> workspacePathChanges = new ArrayList<>();
        private List<ProjectConsoleSettings.Parameter> parameters = new ArrayList<>();
        private List<ImportScript> scripts = new ArrayList<>();
        private List<ImportArtifact> artifacts = new ArrayList<>();
    }
    /** 发布包内可运行的资源及其清单标识。 */
    @Data
    public static class ImportArtifact {
        private String entry, name;
        private String gitBranch, gitCommit, buildSource;
        private long size;
    }
    /** 包内脚本及其与目标脚本仓库的差异。 */
    @Data
    public static class ImportScript {
        private String name, sha256;
        @com.fasterxml.jackson.annotation.JsonIgnore
        private String previousSha256;
        private boolean added, changed;
    }
    /** 确认发布时仅允许补填写入本次确认的新参数。 */
    @Data
    public static class ImportConfirmation {
        private Map<String, String> parameterValues = new LinkedHashMap<>();
    }
    /** 仅导入文件和配置，绝不部署或启动项目。 */
    @Data
    public static class ImportResult {
        private Long configId;
        private String code;
        private boolean updated;
        private int addedArtifacts, addedScripts;
        private List<WorkspacePathChange> workspacePathChanges = new ArrayList<>();
        private Map<String, String> scriptIds = new LinkedHashMap<>();
        private Map<String, Long> artifactIds = new LinkedHashMap<>();
        private String message = "已导入配置与资源，未启动服务，未执行 SQL";
    }
}
