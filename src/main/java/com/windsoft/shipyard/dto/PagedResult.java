package com.windsoft.shipyard.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 兼容客户端的记录列表与后续页标志
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PagedResult<T> {
    private List<T> items;
    private boolean hasMore;
}
