package com.windsoft.shipyard.dto;

import com.baomidou.mybatisplus.core.metadata.IPage;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 分页记录及完整分页元数据
 */
@Data
@AllArgsConstructor
public class PageVO<T> {

    private List<T> items;
    private Long current;
    private Long size;
    private Long total;
    private Long pages;
    private Boolean hasMore;

    /**
     * 将框架分页结果转换为接口分页数据。
     *
     * @param page 数据库分页查询结果
     * @param <T> 接口记录类型
     * @return 保留记录和分页元数据的响应数据
     */
    public static <T> PageVO<T> from(IPage<T> page) {
        return new PageVO<>(page.getRecords(), page.getCurrent(), page.getSize(),
                page.getTotal(), page.getPages(), page.getCurrent() < page.getPages());
    }
}
