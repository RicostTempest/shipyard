package com.windsoft.shipyard.config;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * @author xiesong
 * @date 2025/11/13
 * @description LocalDateTime自定义转换
 */
@MappedTypes(LocalDateTime.class)
public class LongToLocalDateTimeTypeHandler extends BaseTypeHandler<LocalDateTime> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, LocalDateTime parameter, JdbcType jdbcType) throws SQLException {
        if (parameter != null) {
            ps.setLong(i, localDateTimeToTimestamp(parameter));
        } else {
            ps.setNull(i, jdbcType.TYPE_CODE);
        }
    }

    @Override
    public LocalDateTime getNullableResult(ResultSet rs, String columnName) throws SQLException {
        Long timestamp = rs.getLong(columnName);
        if (rs.wasNull()) {
            return null;
        }
        return timestampToLocalDateTime(timestamp);
    }

    @Override
    public LocalDateTime getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        Long timestamp = rs.getLong(columnIndex);
        if (rs.wasNull()) {
            return null;
        }
        return timestampToLocalDateTime(timestamp);
    }

    @Override
    public LocalDateTime getNullableResult(java.sql.CallableStatement cs, int columnIndex) throws SQLException {
        Long timestamp = cs.getLong(columnIndex);
        if (cs.wasNull()) {
            return null;
        }
        return timestampToLocalDateTime(timestamp);
    }

    private Long localDateTimeToTimestamp(LocalDateTime localDateTime) {
        return localDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private LocalDateTime timestampToLocalDateTime(Long timestamp) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(timestamp), ZoneId.systemDefault());
    }
}
