package com.windsoft.base.core.response;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.Data;

import javax.validation.constraints.Max;
import javax.validation.constraints.Min;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 一基页码与有限页面大小的公共分页请求
 */
@Data
public class PageQuery {

    private static final int MAX_PAGE_SIZE = 100;

    @Min(value = 1, message = "页码必须大于等于1")
    @Max(value = Integer.MAX_VALUE, message = "页码超出支持范围")
    private long current = 1;

    @Min(value = 1, message = "每页数量必须大于等于1")
    @Max(value = MAX_PAGE_SIZE, message = "每页数量不能超过100")
    private long size = 10;

    /**
     * 校验分页参数并转换为数据库分页对象。
     *
     * @param <T> 分页记录类型
     * @return 保留页码与页面大小的 MyBatis-Plus 分页对象
     * @throws IllegalArgumentException 页码或页面大小越界时抛出
     */
    public <T> Page<T> toPage() {
        if (current < 1 || current > Integer.MAX_VALUE || size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("分页参数无效，页码从1开始，每页数量为1至100");
        }
        return new Page<>(current, size);
    }
}
