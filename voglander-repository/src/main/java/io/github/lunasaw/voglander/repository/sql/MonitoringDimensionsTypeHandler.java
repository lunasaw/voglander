package io.github.lunasaw.voglander.repository.sql;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;

import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.StringTypeHandler;

/** 仅在写入监控维度时让 PostgreSQL 从目标列推断 JSONB，其他数据库仍按字符串绑定。 */
public final class MonitoringDimensionsTypeHandler extends StringTypeHandler {

    @Override
    public void setNonNullParameter(PreparedStatement statement, int index, String value, JdbcType jdbcType)
        throws SQLException {
        if ("PostgreSQL".equals(statement.getConnection().getMetaData().getDatabaseProductName())) {
            statement.setObject(index, value, Types.OTHER);
        } else {
            super.setNonNullParameter(statement, index, value, jdbcType);
        }
    }
}
