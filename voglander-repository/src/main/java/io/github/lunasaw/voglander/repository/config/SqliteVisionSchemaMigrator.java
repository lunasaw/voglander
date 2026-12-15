package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "voglander.vision.enabled", havingValue = "true")
public class SqliteVisionSchemaMigrator implements RequiresSqliteSchema {
    private final DataSource dataSource;

    public SqliteVisionSchemaMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @PostConstruct
    void migrate() {
        if (DatabaseTypeDetector.detectDbType(dataSource) == DbType.SQLITE) {
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/sqlite/1.0.11-vision-task-events.sql")).execute(dataSource);
        }
    }
}
