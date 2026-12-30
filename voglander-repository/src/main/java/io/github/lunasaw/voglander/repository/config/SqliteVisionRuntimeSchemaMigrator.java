package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/** Additive schema for the first continuous vision pipeline runtime. */
@Component
@ConditionalOnExpression("${voglander.vision-runtime.enabled:false} || ${voglander.vision.enabled:false}")
public class SqliteVisionRuntimeSchemaMigrator implements RequiresSqliteSchema {
    private final DataSource dataSource;
    private final boolean runtime;

    public SqliteVisionRuntimeSchemaMigrator(DataSource dataSource,
        @Value("${voglander.vision-runtime.enabled:false}") boolean runtime) {
        this.runtime = runtime;
        this.dataSource = dataSource;
    }

    @PostConstruct
    void migrate() {
        if (DatabaseTypeDetector.detectDbType(dataSource) == DbType.SQLITE) {
            var scripts = new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/sqlite/1.0.27-vision-plugin-events.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.60-vision-plugin-runtime.sql"));
            if (runtime) {
                scripts.addScript(new ClassPathResource("db/migration/sqlite/1.0.63-vision-template.sql"));
                scripts.addScript(new ClassPathResource("db/migration/sqlite/1.0.64-vision-template-draft.sql"));
            }
            scripts.execute(dataSource);
        }
    }
}
