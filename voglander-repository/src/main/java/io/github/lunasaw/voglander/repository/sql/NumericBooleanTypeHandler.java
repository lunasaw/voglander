package io.github.lunasaw.voglander.repository.sql;

import java.sql.PreparedStatement;
import java.sql.SQLException;

import org.apache.ibatis.type.BooleanTypeHandler;
import org.apache.ibatis.type.JdbcType;

/** 仅用于显式标注的 0/1 数值列，沿用 JDBC 的布尔值读取和空值处理。 */
public final class NumericBooleanTypeHandler extends BooleanTypeHandler {

    @Override
    public void setNonNullParameter(PreparedStatement statement, int index, Boolean value, JdbcType jdbcType)
        throws SQLException {
        statement.setShort(index, (short) (value ? 1 : 0));
    }
}
