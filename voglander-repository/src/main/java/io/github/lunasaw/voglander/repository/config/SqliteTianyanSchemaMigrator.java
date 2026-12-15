package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "voglander.tianyan", name = "enabled", havingValue = "true")
public class SqliteTianyanSchemaMigrator implements RequiresSqliteSchema {
    private final DataSource dataSource;

    public SqliteTianyanSchemaMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @PostConstruct
    void migrate() {
        if (DatabaseTypeDetector.detectDbType(dataSource) == DbType.SQLITE) {
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/sqlite/1.0.16-tianyan-demo.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.17-tianyan-fixed-fixture.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.18-tianyan-event-lifecycle.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.21-tianyan-region-task-snapshot.sql")).execute(dataSource);
        }
    }
}
