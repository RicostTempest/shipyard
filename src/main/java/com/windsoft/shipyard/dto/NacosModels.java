package com.windsoft.shipyard.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;
import lombok.Value;

import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-25
 * @description Nacos 源、命名空间与配置管理接口模型
 */
public final class NacosModels {
    private NacosModels() {
    }

    @Getter
    @Setter
    public static class SourceInput {
        private String name;
        private String address;
        private String username;
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        private String password;
    }

    @Value
    public static class SourceView {
        String id;
        String name;
        String address;
        String username;
    }

    @Value
    public static class Namespace {
        String id;
        String name;
    }

    @Value
    public static class ConfigSummary {
        String dataId;
        String group;
        String type;
        String appName;
    }

    @Value
    public static class ConfigPage {
        List<ConfigSummary> items;
        int total;
    }

    @Value
    public static class ConfigDetail {
        String content;
        String type;
        String revision;
    }

    @Getter
    @Setter
    public static class PublishInput {
        private String namespace;
        private String dataId;
        private String group;
        private String type;
        private String content;
        private String revision;
    }
}
