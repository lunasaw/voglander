package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.Map;

import javax.sql.DataSource;

import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.handlers.AnnotationHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;

import io.github.lunasaw.voglander.repository.entity.PushProxyDO;
import io.github.lunasaw.voglander.repository.mapper.PushProxyMapper;
import io.github.lunasaw.voglander.repository.mapper.StreamProxyMapper;

class PushProxyMappingTest {
    @Test
    void quotesOnlyPushSchemaOnMysql() throws Exception {
        checkMapping("MySQL", "`schema`");
    }

    @Test
    void rebuildsMetadataWhenDialectChanges() throws Exception {
        checkMapping("SQLite", "schema");
        checkMapping("MySQL", "`schema`");
        checkMapping("PostgreSQL", "schema");
        checkMapping("MySQL", "`schema`");
        checkMapping("SQLite", "schema");
    }

    @Test
    void keepsOtherFieldsAndTablesUnquoted() throws Exception {
        checkMapping("Unknown", "schema");
        checkMapping("PostgreSQL", "schema");
        checkMapping("SQLite", "schema");
    }

    @Test
    void preservesCustomHandlerAndAnnotationOptions() throws Exception {
        for (String product : new String[]{"PostgreSQL", "MySQL", "SQLite"}) {
            var original = mock(AnnotationHandler.class, CALLS_REAL_METHODS);
            var schema = PushProxyDO.class.getDeclaredField("schema");
            var id = PushProxyDO.class.getDeclaredField("id");
            var method = PushProxyDO.class.getMethod("getSchema");
            var options = org.springframework.core.annotation.AnnotationUtils.synthesizeAnnotation(
                Map.of("jdbcType", org.apache.ibatis.type.JdbcType.VARCHAR), TableField.class, schema);
            when(original.getAnnotation(schema, TableField.class)).thenReturn(options);
            context(product).withBean(AnnotationHandler.class, () -> original).run(ctx -> {
                assertNull(ctx.getStartupFailure());
                var config = ctx.getBean(SqlSessionFactory.class).getConfiguration();
                var actual = GlobalConfigUtils.getGlobalConfig(config).getAnnotationHandler();
                if (!"MySQL".equals(product)) {
                    assertSame(original, actual);
                    return;
                }
                var mapped = actual.getAnnotation(schema, TableField.class);
                assertEquals("`schema`", mapped.value());
                assertEquals(options.jdbcType(), mapped.jdbcType());
                clearInvocations(original);
                actual.getAnnotation(id, TableId.class);
                actual.isAnnotationPresent(id, TableId.class);
                actual.getAnnotation(PushProxyDO.class, TableName.class);
                actual.isAnnotationPresent(PushProxyDO.class, TableName.class);
                actual.getAnnotation(method, Deprecated.class);
                actual.isAnnotationPresent(method, Deprecated.class);
                verify(original).getAnnotation(id, TableId.class);
                verify(original).isAnnotationPresent(id, TableId.class);
                verify(original).getAnnotation(PushProxyDO.class, TableName.class);
                verify(original).isAnnotationPresent(PushProxyDO.class, TableName.class);
                verify(original).getAnnotation(method, Deprecated.class);
                verify(original).isAnnotationPresent(method, Deprecated.class);
            });
        }
    }

    private ApplicationContextRunner context(String product) throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn(product);
        when(metadata.getURL()).thenReturn("jdbc:test");

        return new ApplicationContextRunner()
            .withBean(DataSource.class, () -> source)
            .withUserConfiguration(MybatisPlusConfig.class, MybatisPlusAutoConfiguration.class)
            .withPropertyValues("mybatis-plus.configuration.map-underscore-to-camel-case=true");
    }

    private void checkMapping(String product, String column) throws Exception {
        context(product).run(context -> {
            assertNull(context.getStartupFailure());
            var config = context.getBean(SqlSessionFactory.class).getConfiguration();
            assertEquals("Unknown".equals(product) ? null : product.toLowerCase(java.util.Locale.ROOT), config.getDatabaseId());
            var table = TableInfoHelper.getTableInfo(PushProxyDO.class);
            assertSame(config, table.getConfiguration());
            assertEquals("tb_push_proxy", table.getTableName());
            assertEquals(IdType.AUTO, table.getIdType());
            var entity = new PushProxyDO();
            entity.setId(2L);
            entity.setSchema("rtsp");
            var filter = Wrappers.<PushProxyDO>lambdaQuery().eq(PushProxyDO::getSchema, "rtsp");
            String select = sql(config, "selectList", Map.of("ew", filter));
            assertTrue(select.contains("dst_url," + column + ",status"), select);
            assertTrue(select.contains("WHERE (" + column + " = ?)"), select);
            String insert = sql(config, "insert", entity);
            assertTrue(insert.contains(column), insert);
            String update = sql(config, "updateById", Map.of("et", entity));
            assertTrue(update.contains(column + "=?") && update.endsWith("WHERE id=?"), update);
            String other = config.getMappedStatement(StreamProxyMapper.class.getName() + ".selectById")
                .getBoundSql(1L).getSql();
            assertFalse(other.contains("`"), other);
        });
    }

    private String sql(Configuration config, String method, Object parameters) {
        return config.getMappedStatement(PushProxyMapper.class.getName() + "." + method)
            .getBoundSql(parameters).getSql().replaceAll("\\s+", " ").trim();
    }
}
