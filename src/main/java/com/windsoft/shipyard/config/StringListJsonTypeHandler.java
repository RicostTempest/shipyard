package com.windsoft.shipyard.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 字符串列表与数据库 JSON 文本之间的转换处理器
 */
@MappedTypes(List.class)
public class StringListJsonTypeHandler extends BaseTypeHandler<List<String>> {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<List<String>>() {
    };

    /**
     * 将字符串列表写入 JSON 文本字段。
     *
     * @param ps JDBC 预编译语句
     * @param i 参数位置
     * @param parameter 待写入的字符串列表
     * @param jdbcType JDBC 字段类型
     * @throws SQLException JSON 序列化或数据库写入失败时抛出
     */
    @Override
    public void setNonNullParameter(PreparedStatement ps,
                                    int i,
                                    List<String> parameter,
                                    JdbcType jdbcType) throws SQLException {
        try {
            ps.setString(i, OBJECT_MAPPER.writeValueAsString(parameter));
        } catch (Exception ex) {
            throw new SQLException("Failed to serialize string list", ex);
        }
    }

    /**
     * 按字段名读取 JSON 字符串列表。
     *
     * @param rs JDBC 查询结果
     * @param columnName 字段名
     * @return 解析后的字符串列表
     * @throws SQLException JSON 解析失败时抛出
     */
    @Override
    public List<String> getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parse(rs.getString(columnName));
    }

    /**
     * 按字段序号读取 JSON 字符串列表。
     *
     * @param rs JDBC 查询结果
     * @param columnIndex 字段序号
     * @return 解析后的字符串列表
     * @throws SQLException JSON 解析失败时抛出
     */
    @Override
    public List<String> getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parse(rs.getString(columnIndex));
    }

    /**
     * 从存储过程结果读取 JSON 字符串列表。
     *
     * @param cs JDBC 存储过程语句
     * @param columnIndex 字段序号
     * @return 解析后的字符串列表
     * @throws SQLException JSON 解析失败时抛出
     */
    @Override
    public List<String> getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parse(cs.getString(columnIndex));
    }

    private List<String> parse(String json) throws SQLException {
        if (json == null || json.trim().isEmpty()) {
            return new ArrayList<>();
        }
        try {
            return OBJECT_MAPPER.readValue(json, STRING_LIST_TYPE);
        } catch (Exception ex) {
            throw new SQLException("Failed to parse string list JSON", ex);
        }
    }
}
