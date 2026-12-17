package com.windsoft.shipyard.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.windsoft.shipyard.entity.UploadedFile;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description 上传制品单表查询与持久化接口
 */
@Mapper
public interface UploadedFileMapper extends BaseMapper<UploadedFile> {

    /**
     * 按上传时间和主键倒序查询有效制品。
     *
     * @return 未删除的制品列表
     */
    default List<UploadedFile> findByStatusOrderByUploadTimeDesc() {
        return selectList(new LambdaQueryWrapper<UploadedFile>()
                .and(query -> query.isNull(UploadedFile::getConfigId).or()
                        .notInSql(UploadedFile::getConfigId, "SELECT id FROM deploy_config WHERE code = 'quick-deploy-platform'"))
                .ne(UploadedFile::getStatus, UploadedFile.FileStatus.DELETED.getValue())
                .orderByDesc(UploadedFile::getUploadTime).orderByDesc(UploadedFile::getId));
    }

    /**
     * 查询最近已匹配部署配置的制品。
     *
     * @param limit 最大记录数量，负数沿用 SQLite 的不限制语义
     * @return 最近匹配成功且未删除的制品
     */
    default List<UploadedFile> findRecentMatchedFiles(@Param("limit") int limit) {
        return selectList(new LambdaQueryWrapper<UploadedFile>()
                .notInSql(UploadedFile::getConfigId, "SELECT id FROM deploy_config WHERE code = 'quick-deploy-platform'")
                .isNotNull(UploadedFile::getConfigId)
                .ne(UploadedFile::getStatus, UploadedFile.FileStatus.DELETED.getValue())
                .orderByDesc(UploadedFile::getUploadTime).orderByDesc(UploadedFile::getId)
                .last("LIMIT " + limit));
    }

    /**
     * 查询指定配置最近上传的制品。
     *
     * @param configId 部署配置主键
     * @param limit 最大记录数量，负数沿用 SQLite 的不限制语义
     * @return 指定配置未删除的制品
     */
    default List<UploadedFile> findByConfigIdOrderByUploadTimeDesc(@Param("configId") Long configId,
                                                               @Param("limit") int limit) {
        return selectList(new LambdaQueryWrapper<UploadedFile>()
                .eq(UploadedFile::getConfigId, configId)
                .ne(UploadedFile::getStatus, UploadedFile.FileStatus.DELETED.getValue())
                .orderByDesc(UploadedFile::getUploadTime).orderByDesc(UploadedFile::getId)
                .last("LIMIT " + limit));
    }

    /**
     * 查询指定配置全部有效制品，供保留数量控制使用。
     *
     * @param configId 部署配置主键
     * @return 指定配置未删除的制品
     */
    default List<UploadedFile> findAllByConfigIdOrderByUploadTimeDesc(@Param("configId") Long configId) {
        return selectList(new LambdaQueryWrapper<UploadedFile>()
                .eq(UploadedFile::getConfigId, configId)
                .ne(UploadedFile::getStatus, UploadedFile.FileStatus.DELETED.getValue())
                .orderByDesc(UploadedFile::getUploadTime).orderByDesc(UploadedFile::getId));
    }

    /**
     * 查询尚未匹配部署配置的有效制品。
     *
     * @return 需要补充配置关联的制品
     */
    default List<UploadedFile> findUnmatchedFiles() {
        return selectList(new LambdaQueryWrapper<UploadedFile>()
                .isNull(UploadedFile::getConfigId)
                .ne(UploadedFile::getStatus, UploadedFile.FileStatus.DELETED.getValue())
                .orderByDesc(UploadedFile::getUploadTime).orderByDesc(UploadedFile::getId));
    }
}
