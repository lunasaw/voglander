package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/** Additive schema for the first continuous vision pipeline runtime. */
@Component
@ConditionalOnExpression("${voglander.vision-runtime.enabled:false} || ${voglander.vision.enabled:false}")
public class SqliteVisionRuntimeSchemaMigrator implements RequiresSqliteSchema {
    private final DataSource dataSource;

    public SqliteVisionRuntimeSchemaMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @PostConstruct
    void migrate() {
        if (DatabaseTypeDetector.detectDbType(dataSource) == DbType.SQLITE) {
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/sqlite/1.0.27-vision-plugin-events.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.60-vision-plugin-runtime.sql")).execute(dataSource);
        }
    }
}
