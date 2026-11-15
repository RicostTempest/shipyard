package com.windsoft.shipyard.dto;

import javax.validation.constraints.NotNull;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 制品文件名匹配测试请求
 */
@Data
public class PatternTestRequest {

    /** 文件名正则表达式。 */
    @NotNull(message = "匹配规则不能为空")
    private String pattern;

    /** 待测试的制品文件名。 */
    @NotNull(message = "文件名不能为空")
    private String filename;

}
