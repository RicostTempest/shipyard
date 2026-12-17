package com.windsoft.shipyard.dto;

import lombok.Data;
import java.util.List;
import java.util.ArrayList;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 防火墙真实能力、运行状态与规则，不将权限错误当作关闭
 */
@Data
public class FirewallStatus {
    private String backend;
    private String state;
    private String message;
    private boolean writable;
    private String scope = "当前操作系统网络命名空间";
    private List<Rule> rules = new ArrayList<>();

    /**
     * @author xiesong
     * @date 2026-11-17
     * @description 原生规则及平台管理标记
     */
    @Data
    public static class Rule {
        private String id;
        private String description;
        private boolean managed;
    }
}
