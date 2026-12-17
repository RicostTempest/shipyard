package com.windsoft.shipyard.dto;

import lombok.Data;
import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 项目运行日志只读时间窗口及分页参数，不接受任意文件路径或命令
 */
@Data
public class ProjectLogQuery {
    /** RFC3339 起始时间，必须包含偏移；含此时刻。 */
    @NotBlank @Size(max = 64)
    private String since;
    /** RFC3339 结束时间，必须包含偏移；不含此时刻。 */
    @NotBlank @Size(max = 64)
    private String until;
    /** 解析没有偏移的日志时间所用 IANA 时区。 */
    @NotBlank @Size(max = 64)
    private String timezone = "Asia/Shanghai";
    /** 最大返回物理行数，堆栈续行继承上一时间。 */
    @Min(1) @Max(500)
    private int limit = 200;
    /** 上一页返回的游标，绑定项目、时间和文件快照。 */
    @Size(max = 4096)
    private String cursor;
}
