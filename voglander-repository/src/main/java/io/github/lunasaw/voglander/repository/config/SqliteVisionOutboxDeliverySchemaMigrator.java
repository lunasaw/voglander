package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/** Applies the additive outbox delivery migration after the base vision tables. */
@Component
@ConditionalOnExpression("${voglander.vision-runtime.enabled:false} || ${voglander.vision.enabled:false}")
public class SqliteVisionOutboxDeliverySchemaMigrator {
    private final DataSource dataSource;
    @SuppressWarnings("unused")
    private final SqliteVisionRuntimeSchemaMigrator baseMigration;

    public SqliteVisionOutboxDeliverySchemaMigrator(DataSource dataSource,
        SqliteVisionRuntimeSchemaMigrator baseMigration) {
        this.dataSource = dataSource;
        this.baseMigration = baseMigration;
    }

    @PostConstruct
    void migrate() {
        if (DatabaseTypeDetector.detectDbType(dataSource) == DbType.SQLITE) {
            new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/sqlite/1.0.62-vision-outbox-delivery.sql")).execute(dataSource);
        }
    }
}
