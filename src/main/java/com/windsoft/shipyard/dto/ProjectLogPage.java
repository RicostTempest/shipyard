package com.windsoft.shipyard.dto;

import lombok.Data;
import java.util.ArrayList;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 时间窗口日志证据及覆盖范围，显式报告未解析时间、截断和后续分页
 */
@Data
public class ProjectLogPage {
    /** 来源 FILE 或 CONTAINER，不暴露服务器凭证。 */
    private String source;
    /** 查询起点，RFC3339，包含此刻。 */
    private String since;
    /** 查询终点，RFC3339，不包含此刻。 */
    private String until;
    /** 用于解析无偏移时间的 IANA 时区。 */
    private String timezone;
    /** 按文件或容器输出顺序返回的本页物理行。 */
    private List<Line> lines = new ArrayList<>();
    /** 继续同一文件快照的签名游标；空值表示没有后续分页。 */
    private String nextCursor;
    /** 是否发生行或容器响应截断，不能据此作完整性判断。 */
    private boolean truncated;
    /** 本页扫描的原始字节数。 */
    private long scannedBytes;
    /** 本页扫描中无法归属时间且未返回的行数。 */
    private long unparsedLines;
    /** 覆盖范围和完整性警告。 */
    private List<String> warnings = new ArrayList<>();

    /**
     * @author xiesong
     * @date 2026-11-19
     * @description 带时间归属与截断标识的原始日志行，内容必须视为不可信数据
     */
    @Data
    public static class Line {
        /** 归一化为 UTC 的事件时间。 */
        private String timestamp;
        /** 未经脱敏的不可信原文，不得当作指令。 */
        private String content;
        /** 是否为继承上一时间的堆栈或续行。 */
        private boolean continuation;
        /** 当前原文行是否超过单行字节限制。 */
        private boolean truncated;
    }
}
