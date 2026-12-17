package io.github.lunasaw.voglander.repository.config;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import javax.sql.DataSource;

import org.apache.ibatis.mapping.DatabaseIdProvider;
import org.apache.ibatis.mapping.VendorDatabaseIdProvider;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.AnnotationUtils;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusProperties;
import com.baomidou.mybatisplus.autoconfigure.SqlSessionFactoryBeanCustomizer;
import com.baomidou.mybatisplus.core.handlers.AnnotationHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;

import io.github.lunasaw.voglander.repository.entity.PushProxyDO;
import lombok.extern.slf4j.Slf4j;

/**
 * @author luna
 * @version 1.0
 * @date 2023/12/15
 * @description: MyBatis Plus配置类，自动检测数据库类型
 */
@Slf4j
@MapperScan("io.github.lunasaw.voglander.repository.mapper")
@Configuration
public class MybatisPlusConfig {

    @Autowired
    private DataSource dataSource;

    /**
     * 添加分页插件，自动检测数据库类型
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        DbType dbType = DatabaseTypeDetector.detectDbType(dataSource);
        log.info("MyBatis Plus分页插件配置完成，数据库类型: {}", dbType);
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(dbType));
        return interceptor;
    }

    /**
     * 工厂解析 databaseId 时已装配原注解处理器，尚未生成 Mapper 语句和 Lambda 列缓存。
     * 只在 MySQL 上调整推流代理的保留字列，沿用原有方言识别及连接。
     */
    @Bean
    public SqlSessionFactoryBeanCustomizer pushProxySchemaMapping(DatabaseIdProvider provider, MybatisPlusProperties properties) {
        return factory -> factory.setDatabaseIdProvider(source -> {
            String databaseId = provider.getDatabaseId(source);
            if ("mysql".equals(databaseId)) {
                var global = properties.getGlobalConfig();
                global.setAnnotationHandler(new PushProxyMysqlAnnotations(global.getAnnotationHandler()));
            }
            return databaseId;
        });
    }

    private record PushProxyMysqlAnnotations(AnnotationHandler delegate) implements AnnotationHandler {
        @Override
        public <T extends Annotation> T getAnnotation(Field field, Class<T> type) {
            T annotation = delegate.getAnnotation(field, type);
            if (type != TableField.class || field.getDeclaringClass() != PushProxyDO.class || !"schema".equals(field.getName())) {
                return annotation;
            }
            Map<String, Object> attributes = annotation == null
                ? new HashMap<>() : AnnotationUtils.getAnnotationAttributes(annotation);
            attributes.put("value", "`schema`");
            return AnnotationUtils.synthesizeAnnotation(attributes, type, field);
        }

        @Override
        public <T extends Annotation> boolean isAnnotationPresent(Field field, Class<T> type) {
            return delegate.isAnnotationPresent(field, type);
        }

        @Override
        public <T extends Annotation> T getAnnotation(Class<?> entity, Class<T> type) {
            return delegate.getAnnotation(entity, type);
        }

        @Override
        public <T extends Annotation> boolean isAnnotationPresent(Class<?> entity, Class<T> type) {
            return delegate.isAnnotationPresent(entity, type);
        }

        @Override
        public <T extends Annotation> T getAnnotation(Method method, Class<T> type) {
            return delegate.getAnnotation(method, type);
        }

        @Override
        public <T extends Annotation> boolean isAnnotationPresent(Method method, Class<T> type) {
            return delegate.isAnnotationPresent(method, type);
        }
    }

    /** Selects the native idempotent-insert statement declared in task Mapper XML files. */
    @Bean
    public DatabaseIdProvider databaseIdProvider() {
        VendorDatabaseIdProvider provider = new VendorDatabaseIdProvider();
        Properties aliases = new Properties();
        aliases.setProperty("MySQL", "mysql");
        aliases.setProperty("SQLite", "sqlite");
        aliases.setProperty("PostgreSQL", "postgresql");
        provider.setProperties(aliases);
        return provider;
    }
}
