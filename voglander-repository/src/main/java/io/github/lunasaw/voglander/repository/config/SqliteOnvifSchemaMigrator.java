package io.github.lunasaw.voglander.repository.config;

import com.baomidou.mybatisplus.annotation.DbType;
import javax.sql.DataSource;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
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
            if (!onvifSchemaAndMenuReady(new JdbcTemplate(dataSource))) {
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql"),
                    new ClassPathResource("db/migration/sqlite/1.0.13-onvif-credential-rules.sql"),
                    new ClassPathResource("db/migration/sqlite/1.0.15-onvif-menu-placement.sql"))
                    .execute(dataSource);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.47-retire-protocol-lab.sql"))
                .execute(dataSource);
        }
    }

    private static boolean onvifSchemaAndMenuReady(JdbcTemplate jdbc) {
        Integer tables = jdbc.queryForObject(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('tb_onvif_device', 'tb_onvif_credential_rule')",
            Integer.class);
        if (tables == null || tables < 2) {
            return false;
        }
        Integer hasMenuTable = jdbc.queryForObject(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='tb_menu'", Integer.class);
        if (hasMenuTable == null || hasMenuTable == 0) {
            return true;
        }
        Integer mediaOnvif = jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_menu WHERE menu_code = 'MediaOnvif'", Integer.class);
        return mediaOnvif != null && mediaOnvif > 0;
    }
}
