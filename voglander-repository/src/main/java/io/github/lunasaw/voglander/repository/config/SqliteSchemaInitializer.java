package io.github.lunasaw.voglander.repository.config;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import com.baomidou.mybatisplus.annotation.DbType;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

/**
 * SQLite 启动入口。只在同一事务内确认空库后才允许执行含 DROP 的全量脚本。
 * 已知旧库沿用各版本迁移和授权规则，残缺或未知库保留现场并阻断启动。
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "voglander.sqlite.schema-init.enabled", havingValue = "true", matchIfMissing = true)
public class SqliteSchemaInitializer {

    @Autowired(required = false)
    private DataSource dataSource;

    @Autowired(required = false)
    private SqliteImageSchemaMigrator imageSchemaMigrator;

    @Autowired(required = false)
    private SqliteBusinessTaskSchemaMigrator businessTaskSchemaMigrator;

    private volatile boolean eventMenuMigrated;

    public boolean isEventMenuMigrated() {
        return eventMenuMigrated;
    }

    @PostConstruct
    public void initSchemaIfEmpty() {
        if (dataSource == null || DatabaseTypeDetector.detectDbType(dataSource) != DbType.SQLITE) {
            return;
        }

        var initial = new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"));
        var runtime = runtimeSettings();
        var streamProxyLifecycle = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.36-stream-proxy-lifecycle.sql"));
        streamProxyLifecycle.setSeparator("@@");
        var pushProxyInsertToken = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.37-push-proxy-insert-token.sql"));
        pushProxyInsertToken.setSeparator("@@");
        var managedPair = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.38-managed-cascade-pair.sql"));
        var iptvCatalog = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.39-iptv-catalog.sql"));
        var deviceExport = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.40-device-export.sql"));
        try {
            var contract = SqliteSchemaContract.fromScripts(initial, runtime, streamProxyLifecycle, pushProxyInsertToken,
                managedPair, iptvCatalog, deviceExport);
            inTransaction(connection -> {
                // Keep the read snapshot until commit. A competing writer must never cause a stale empty
                // decision to be reused on another connection or after a lock upgrade failure.
                if (SqliteSchemaContract.isEmpty(connection)) {
                    initial.populate(connection);
                    log.debug("SQLite 空库已执行全量脚本，验证结构");
                }
                contract.verifyBeforeMigration(connection);
            });

            // Each existing migrator owns its atomic DDL + history entry and can resume after rollback.
            migrateBusinessTaskSchema();
            migrateImageSchema();
            inTransaction(connection -> {
                runtime.populate(connection);
                contract.verifyAndRecordRuntime(connection);
                contract.migrateStreamProxyLifecycle(connection, streamProxyLifecycle);
                contract.migratePushProxyInsertToken(connection, pushProxyInsertToken);
                contract.migrateAdditiveTables(connection);
                contract.migrateDeviceEventAdminAcl(connection);
            });
            // Do not move this data migration into the additive DDL verifier.
            var applied = new java.util.concurrent.atomic.AtomicBoolean();
            inTransaction(connection -> applied.set(contract.migrateDeviceEventMenu(connection)));
            this.eventMenuMigrated = applied.get();
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 初始化失败，保留原库并核验备份与结构", e);
        }
    }

    private void inTransaction(SchemaStep step) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                step.execute(connection);
                connection.commit();
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                    // Switching to auto-commit after a failed rollback could commit partial work.
                    throw failure;
                }
                if (autoCommit) connection.setAutoCommit(true);
                throw failure;
            }
            if (autoCommit) connection.setAutoCommit(true);
        }
    }

    @FunctionalInterface
    private interface SchemaStep {
        void execute(Connection connection) throws SQLException;
    }

    private void migrateImageSchema() {
        SqliteImageSchemaMigrator migrator = imageSchemaMigrator;
        if (migrator == null) {
            migrator = new SqliteImageSchemaMigrator();
            migrator.setDataSource(dataSource);
        }
        migrator.migrate();
    }

    private static ResourceDatabasePopulator runtimeSettings() {
        return new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.22-image-collection-region-rule.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.23-image-collection-region-dispatch.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.24-onvif-network-settings.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.28-cascade-attempt-fence.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.30-cascade-invite-ticket.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.35-cascade-media-lifecycle.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.55-monitoring.sql"));
    }

    private void migrateBusinessTaskSchema() {
        SqliteBusinessTaskSchemaMigrator migrator = businessTaskSchemaMigrator;
        if (migrator == null) {
            migrator = new SqliteBusinessTaskSchemaMigrator();
            migrator.setDataSource(dataSource);
        }
        migrator.migrate();
    }
}
