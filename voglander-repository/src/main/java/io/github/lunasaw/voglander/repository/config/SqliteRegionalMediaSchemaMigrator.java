package io.github.lunasaw.voglander.repository.config;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.annotation.DbType;
import jakarta.annotation.PostConstruct;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** SQLite counterpart of 1.0.13. This feature still initializes when the base initializer is disabled. */
@Component
public class SqliteRegionalMediaSchemaMigrator implements RequiresSqliteSchema {
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;

    public SqliteRegionalMediaSchemaMigrator(JdbcTemplate jdbc, DataSource dataSource) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
    }

    @PostConstruct
    public void migrate() {
        if (DatabaseTypeDetector.detectDbType(dataSource) != DbType.SQLITE) return;
        jdbc.execute("CREATE TABLE IF NOT EXISTS tb_regional_media_policy "
            + "(id INTEGER PRIMARY KEY, revision BIGINT NOT NULL, epoch BIGINT NOT NULL, body TEXT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS tb_regional_media_audit "
            + "(revision BIGINT PRIMARY KEY, operator_id VARCHAR(80) NOT NULL, changed_at BIGINT NOT NULL, summary VARCHAR(240) NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS tb_regional_media_lease "
            + "(lease_id VARCHAR(180) PRIMARY KEY, device_id VARCHAR(80) NOT NULL, node_id VARCHAR(80) NOT NULL, "
            + "region VARCHAR(80) NOT NULL, operation VARCHAR(64) NOT NULL, reason VARCHAR(32) NOT NULL, "
            + "created_at BIGINT NOT NULL, releasable_before BIGINT NOT NULL)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_regional_media_lease_node ON tb_regional_media_lease(node_id)");
        try {
            jdbc.update("INSERT INTO tb_regional_media_policy(id, revision, epoch, body) "
                + "SELECT 1, 0, 0, '' WHERE NOT EXISTS (SELECT 1 FROM tb_regional_media_policy WHERE id = 1)");
        } catch (DuplicateKeyException ignored) { /* Another initializer populated the singleton. */ }
    }
}
