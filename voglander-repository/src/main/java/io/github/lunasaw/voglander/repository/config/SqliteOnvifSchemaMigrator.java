package io.github.lunasaw.voglander.repository.config;

import com.baomidou.mybatisplus.annotation.DbType;
import javax.sql.DataSource;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "voglander.sqlite.schema-init.enabled", havingValue = "true", matchIfMissing = true)
public class SqliteOnvifSchemaMigrator implements ApplicationRunner {
    private final DataSource dataSource;

    public SqliteOnvifSchemaMigrator(DataSource dataSource) { this.dataSource = dataSource; }

    @Override
    public void run(ApplicationArguments args) {
        if (DatabaseTypeDetector.detectDbType(dataSource) == DbType.SQLITE) {
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.13-onvif-credential-rules.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.15-onvif-menu-placement.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.47-retire-protocol-lab.sql"))
                .execute(dataSource);
        }
    }
}
