package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

final class SqliteTestSchema {

    static final String PUSH_KEY = "1.0.37-push-proxy-insert-token";
    private static final String LEGACY = "db/legacy-1.0.8.sql";
    private static final Pattern AUTHORITY_TABLE = Pattern.compile(
        "(?im)^\\s*CREATE[ \\t]+TABLE[ \\t]+(?:IF[ \\t]+NOT[ \\t]+EXISTS[ \\t]+)?"
            + "[`\"\\[]?(tb_[a-z0-9_]+)[`\"\\]]?(?=\\s|\\()");

    private SqliteTestSchema() {
    }

    static void prepareLegacy(DataSource source) throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource(LEGACY)).execute(source);
        assertEquals(21, userTables(source).size());
        assertEquals(tablesFrom(LEGACY), userTables(source));
    }

    static void removePushTokenMigration(JdbcTemplate db) {
        db.execute("DROP TRIGGER IF EXISTS trg_push_proxy_insert_token_guard_insert");
        db.execute("DROP TRIGGER IF EXISTS trg_push_proxy_insert_token_guard_update");
        db.execute("DROP TRIGGER IF EXISTS trg_push_proxy_insert_token_assign");
        db.execute("DROP INDEX IF EXISTS uk_push_proxy_insert_token");
        db.execute("ALTER TABLE tb_push_proxy DROP COLUMN insert_token");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", PUSH_KEY);
    }

    // Reconstruct the 1.0.35 schema on a fully initialized disposable database, newest migration first.
    static void restoreRuntime35(JdbcTemplate db) {
        removePushTokenMigration(db);
        db.execute("DROP TRIGGER IF EXISTS trg_stream_proxy_lifecycle_insert");
        db.execute("DROP TRIGGER IF EXISTS trg_stream_proxy_lifecycle_delete");
        db.execute("DROP TRIGGER IF EXISTS trg_stream_proxy_lifecycle_update");
        db.execute("DROP TABLE IF EXISTS tb_stream_proxy_lifecycle");
        db.update("DELETE FROM schema_migration_history WHERE migration_key='1.0.36-stream-proxy-lifecycle'");
    }

    static Set<String> taskTables() throws IOException {
        Set<String> names = tablesFrom(LEGACY, "db/migration/sqlite/1.0.9-durable-business-task-engine.sql");
        names.remove("tb_export_task");
        return names;
    }

    static Set<String> imageTables() throws IOException {
        Set<String> names = taskTables();
        names.addAll(tablesFrom("db/migration/sqlite/1.0.9-image-asset-collection.sql",
            "db/migration/sqlite/1.0.19-image-collection-region.sql",
            "db/migration/sqlite/1.0.20-image-collection-region-settings.sql"));
        return names;
    }

    static Set<String> userTables(DataSource ds) throws Exception {
        Set<String> tables = new TreeSet<>();
        String sql = "SELECT name FROM sqlite_master WHERE type='table' AND substr(name, 1, 3)='tb_'";
        try (Connection conn = ds.getConnection();
            Statement stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) tables.add(rs.getString(1));
        }
        return tables;
    }

    private static Set<String> tablesFrom(String... scripts) throws IOException {
        // Discover declarations without executing the same SQL parser/initializer as the code under test.
        Set<String> names = new TreeSet<>();
        for (String source : scripts) {
            try (var input = new ClassPathResource(source).getInputStream()) {
                var declarations = AUTHORITY_TABLE.matcher(new String(input.readAllBytes(), StandardCharsets.UTF_8));
                while (declarations.find()) names.add(declarations.group(1));
            }
        }
        return names;
    }

    static Set<String> authorityTables() throws IOException {
        Set<String> names = tablesFrom("db/voglander-sqlite.sql",
            "db/migration/sqlite/1.0.21-business-runtime-settings.sql",
            "db/migration/sqlite/1.0.22-image-collection-region-rule.sql",
            "db/migration/sqlite/1.0.23-image-collection-region-dispatch.sql",
            "db/migration/sqlite/1.0.24-onvif-network-settings.sql",
            "db/migration/sqlite/1.0.28-cascade-attempt-fence.sql",
            "db/migration/sqlite/1.0.30-cascade-invite-ticket.sql",
            "db/migration/sqlite/1.0.35-cascade-media-lifecycle.sql",
            "db/migration/sqlite/1.0.36-stream-proxy-lifecycle.sql");
        assertEquals(38, names.size(), "新增或移除权威业务表时须复核迁移范围");
        return names;
    }
}
