package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;
import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/** Versioned, non-destructive opt-in SQLite migration, independent from synthetic vision. */
@Component
@ConditionalOnProperty(name = "voglander.vision-plugins.enabled", havingValue = "true")
public class SqliteVisionPluginSchemaMigrator {
    private final DataSource dataSource;

    public SqliteVisionPluginSchemaMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @PostConstruct
    void migrate() {
        if (DatabaseTypeDetector.detectDbType(dataSource) == DbType.SQLITE) {
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/sqlite/1.0.25-vision-plugin-registry.sql")).execute(dataSource);
        }
    }
}
