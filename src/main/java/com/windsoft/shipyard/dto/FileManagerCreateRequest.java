package com.windsoft.shipyard.dto;
import lombok.Data;
import javax.validation.constraints.NotBlank;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 在已有目录内创建单个空文件或子目录，不覆盖现有内容
 */
@Data
public class FileManagerCreateRequest {
    @NotBlank private String path;
    @NotBlank private String name;
    private boolean directory;
}
