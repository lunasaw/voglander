package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;
import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/** Versioned, non-destructive SQLite registry migration, independent from synthetic vision. */
@Component
public class SqliteVisionPluginSchemaMigrator implements RequiresSqliteSchema {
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
