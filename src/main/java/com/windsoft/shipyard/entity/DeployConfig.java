package com.windsoft.shipyard.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.windsoft.shipyard.config.LongToLocalDateTimeTypeHandler;
import com.windsoft.shipyard.config.StringListJsonTypeHandler;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Pattern;
import java.time.LocalDateTime;
import java.util.List;

/**
 * @author xiesong
 * @date 2025/11/13
 * @description 发布配置
 */
@TableName(value = "deploy_config", autoResultMap = true)
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DeployConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    @NotBlank(message = "配置编码不能为空")
    @Pattern(
            regexp = "(?!\\d+$)[A-Za-z0-9][A-Za-z0-9._-]{0,63}",
            message = "配置编码不能包含空格或使用纯数字，只能包含字母、数字、点、下划线和短横线，最长64位"
    )
    @TableField("code")
    private String code;

    @NotBlank(message = "配置名称不能为空")
    @TableField("name")
    private String name;

    @NotBlank(message = "文件包格式不能为空")
    @TableField("file_pattern")
    private String filePattern;

    @TableField("command")
    private String command;

    @NotBlank(message = "部署路径不能为空")
    @TableField("deploy_path")
    private String deployPath;

    @NotBlank(message = "命令执行方式不能为空")
    @TableField("command_executor")
    private String commandExecutor;

    @TableField("working_directory")
    private String workingDirectory;

    @NotBlank(message = "部署类型不能为空")
    @TableField("deploy_type")
    private String deployType;

    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Long currentArtifactFileId;

    @TableField(value = "frontend_preserve_paths", typeHandler = StringListJsonTypeHandler.class)
    private List<String> frontendPreservePaths;

    @TableField(value = "create_time", fill = FieldFill.INSERT, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime createTime;

    @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE, typeHandler = LongToLocalDateTimeTypeHandler.class)
    private LocalDateTime updateTime;

    @TableField(exist = false)
    private List<UploadedFile> files;

    @TableField(exist = false)
    private Integer fileCount;

    @TableField(exist = false)
    private Long latestFileId;

    @TableField(exist = false)
    private String latestFileName;

    @TableField(exist = false)
    private LocalDateTime latestFileUploadTime;

    @TableField(exist = false)
    private String latestFileUploadTimeText;

    @TableField(exist = false)
    private List<DeployHistory> deployHistories;

    @TableField(exist = false)
    private Integer deployHistoryCount;

    @TableField(exist = false)
    private LocalDateTime latestDeployTime;

    @TableField(exist = false)
    private String latestDeployTimeText;

    @TableField(exist = false)
    private Long totalFileSize;

    @TableField(exist = false)
    private String totalFileSizeText;

    @Getter
    @AllArgsConstructor
    public enum CommandExecutor {
        /** 按运行系统自动选择执行器。 */
        AUTO("AUTO", "自动"),
        /** Windows CMD 执行器。 */
        CMD("CMD", "CMD"),
        /** PowerShell 执行器。 */
        POWERSHELL("POWERSHELL", "PowerShell"),
        /** Bash 执行器。 */
        BASH("BASH", "Bash"),
        /** 直接启动目标进程。 */
        DIRECT("DIRECT", "直接执行");

        private final String code;
        private final String label;

        public static CommandExecutor fromCode(String code) {
            if (code == null || code.trim().isEmpty()) {
                return AUTO;
            }

            for (CommandExecutor executor : values()) {
                if (executor.code.equalsIgnoreCase(code.trim())) {
                    return executor;
                }
            }
            return AUTO;
        }

        public static String normalize(String code) {
            return fromCode(code).getCode();
        }
    }

    @Getter
    @AllArgsConstructor
    public enum DeployType {
        /** 后端制品发布。 */
        BACKEND("BACKEND", "后端部署"),
        /** 平台 Java 脚本。 */
        JAVA_SCRIPT("JAVA_SCRIPT", "Java 启动"),
        /** 平台 Python 脚本。 */
        PYTHON_SCRIPT("PYTHON_SCRIPT", "Python 启动"),
        /** 自由脚本，运行实例由用户维护。 */
        FREE_SCRIPT("FREE_SCRIPT", "自由脚本启动"),
        /** 用户配置本地 Docker 镜像及启动参数。 */
        DOCKER_COMMAND("DOCKER_COMMAND", "Docker 镜像启动"),
        /** 前端站点发布。 */
        FRONTEND("FRONTEND", "前端部署");

        private final String code;
        private final String label;

        /** @return 是否使用平台提供的 Java 或 Python 脚本 */
        public boolean isBuiltinScript() {
            return this == JAVA_SCRIPT || this == PYTHON_SCRIPT;
        }

        /** @return 是否允许通过平台脚本采集实例身份 */
        public boolean capturesScriptRuntime() {
            return this == BACKEND || isBuiltinScript();
        }

        public static DeployType fromCode(String code) {
            if (code == null || code.trim().isEmpty()) {
                return BACKEND;
            }

            for (DeployType deployType : values()) {
                if (deployType.code.equalsIgnoreCase(code.trim())) {
                    return deployType;
                }
            }
            return BACKEND;
        }

        public static String normalize(String code) {
            return fromCode(code).getCode();
        }
    }
}
