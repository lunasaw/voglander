package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;
import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "voglander.vision-plugins", name={"enabled","intake.enabled"}, havingValue="true")
public class SqliteVisionPluginIntakeSchemaMigrator implements RequiresSqliteSchema {
    private final DataSource dataSource;

    public SqliteVisionPluginIntakeSchemaMigrator(DataSource dataSource) {
        this.dataSource=dataSource;
    }

    @PostConstruct
    void migrate() {
        if(DatabaseTypeDetector.detectDbType(dataSource)==DbType.SQLITE) {
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/sqlite/1.0.26-vision-plugin-intake.sql")).execute(dataSource);
        }
    }
}
