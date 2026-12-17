package com.windsoft.shipyard.dto;

import com.windsoft.base.core.response.PageQuery;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Value;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotEmpty;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import javax.validation.constraints.Size;
import java.util.List;
import java.util.Map;

/**
 * @author xiesong
 * @date 2026-11-22
 * @description 服务 Schema 关联、执行及进度统计的数据契约
 */
public final class ServiceSqlSchemaModels {
    private ServiceSqlSchemaModels() {
    }

    @Data
    @EqualsAndHashCode(callSuper = true)
    public static class Search extends PageQuery {
        @Size(max = 256)
        private String name = "";
    }

    @Data
    public static class BindRequest {
        @NotBlank
        @Size(max = 64)
        private String connectionId;
        @Size(max = 128)
        private String database;
        @NotEmpty
        @Size(max = 100)
        private List<@NotBlank @Size(max = 256) String> schemas;
    }

    @Data
    public static class UnbindRequest {
        @NotEmpty
        @Size(max = 100)
        private List<@NotNull @Positive Long> ids;
    }

    @Data
    public static class ExecuteRequest {
        @NotBlank
        @Size(max = 64)
        private String targetKey;
        @NotEmpty
        @Size(max = 100)
        private List<@NotNull @Positive Long> scriptIds;
        @Size(max = 100)
        private Map<Long, String> expectedHashes;
        private boolean confirmed;
    }

    @Data
    public static class Progress {
        private String targetKey;
        private long completed;
    }

    @Value
    public static class BindingView {
        String id;
        String connectionId;
        String connectionName;
        String endpoint;
        String database;
        String schema;
        String targetKey;
        long total;
        long completed;
    }
}
