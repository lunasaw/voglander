package io.github.lunasaw.voglander.repository.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/** Release enforcement selected by scripts/governance/data/check.py. Never reads application settings. */
class SqliteProtectionTest {
    @TempDir Path directory;
    private Path database;
    private DriverManagerDataSource source;
    private JdbcTemplate db;

    @BeforeEach
    void isolate() {
        database = directory.resolve("candidate.db");
        source = new DriverManagerDataSource("jdbc:sqlite:" + database);
        db = new JdbcTemplate(source);
    }

    private void start() {
        var initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", source);
        initializer.initSchemaIfEmpty();
    }

    private void seed() {
        db.update("INSERT INTO tb_device (device_id,name,ip,port,server_ip,status) VALUES(?,?,?,?,?,?)",
            "gate-device", "历史设备", "192.0.2.1", 1234, "192.0.2.2", 1);
        db.update("INSERT INTO tb_user (username,password,nickname,status) VALUES(?,?,?,?)",
            "gate-user", "not-a-login", "历史用户", 0);
    }

    private record Snapshot(List<Map<String,Object>> users, List<Map<String,Object>> devices) {}

    private Snapshot rows() {
        return new Snapshot(db.queryForList("SELECT * FROM tb_user ORDER BY id"),
            db.queryForList("SELECT * FROM tb_device ORDER BY id"));
    }

    private void integrity() {
        assertEquals(List.of("ok"), db.queryForList("PRAGMA integrity_check", String.class));
        assertTrue(db.queryForList("PRAGMA foreign_key_check").isEmpty());
        assertEquals(List.of("uk_device", "uk_username"), db.queryForList(
            "SELECT name FROM sqlite_master WHERE type='index' AND name IN ('uk_device','uk_username') ORDER BY name",
            String.class));
    }

    @Test
    void freshAndRestart() throws Exception {
        start();
        assertEquals(SqliteTestSchema.authorityTables(), SqliteTestSchema.userTables(source));
        seed();
        var before = rows();
        var schema = db.queryForList("SELECT type,name,sql FROM sqlite_master ORDER BY type,name");
        start();
        assertEquals(schema, db.queryForList("SELECT type,name,sql FROM sqlite_master ORDER BY type,name"));
        assertEquals(before, rows());
        integrity();
    }

    @Test
    void legacyUpgradeAfterRollback() throws Exception {
        SqliteTestSchema.prepareLegacy(source);
        seed();
        var before = rows();
        var migrator = new SqliteBusinessTaskSchemaMigrator();
        migrator.setDataSource(source);
        ReflectionTestUtils.setField(migrator, "migrationScript", "db/migration/sqlite/broken-task-migration.sql");
        assertThrows(IllegalStateException.class, migrator::migrate);
        assertEquals(before, rows());
        assertFalse(SqliteTestSchema.userTables(source).contains("tb_biz_task"));
        assertTrue(SqliteTestSchema.userTables(source).contains("tb_export_task"));
        start();
        assertEquals(before, rows());
        assertTrue(SqliteTestSchema.userTables(source).contains("tb_biz_task"));
        start();
        assertEquals(before, rows());
        integrity();
    }

    /** Count-preserving substitution. Keep V02 separate from the P0 decision. */
    @Test
    void unrelatedTableCannotProveCompleteness() throws Exception {
        start();
        db.execute("DROP TABLE tb_user");
        db.execute("CREATE TABLE tb_unrelated(id INTEGER PRIMARY KEY)");
        assertEquals(SqliteTestSchema.authorityTables().size(), SqliteTestSchema.userTables(source).size());
        assertNotEquals(SqliteTestSchema.authorityTables(), SqliteTestSchema.userTables(source));
        try {
            start();
            if (!SqliteTestSchema.userTables(source).contains("tb_user")) {
                System.out.println("[DB-01 V02] missing tb_user accepted despite incompatible table inventory");
            }
        } catch (IllegalStateException refused) {
            System.out.println("[DB-01 V02] incomplete schema refused");
        }
    }

    private boolean lostRows() throws Exception {
        start();
        seed();
        db.execute("DROP TABLE tb_cascade_channel");
        var before = rows();
        assertTrue(before.users.stream().anyMatch(row -> "gate-user".equals(row.get("username"))));
        assertTrue(before.devices.stream().anyMatch(row -> "gate-device".equals(row.get("device_id"))));
        // DriverManagerDataSource closes each connection. Use SQLite's own snapshot operation.
        Path backup = directory.resolve("backup.db");
        db.execute("VACUUM INTO '" + backup.toString().replace("'", "''") + "'");
        try {
            start();
        } catch (IllegalStateException refused) {
            // Failure alone does not establish safety. Compare rows even on rejected startup.
            System.out.println("[DB-01 V01] startup refused, checking preservation");
        }
        var after = rows();
        integrity();
        boolean loss = !before.equals(after);
        System.out.printf("[DB-01 V01] changed=%s users=%d->%d devices=%d->%d%n", loss,
            before.users.size(), after.users.size(), before.devices.size(), after.devices.size());
        Path restored = Files.copy(backup, directory.resolve("restored.db"));
        db = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + restored));
        assertEquals(before, rows(), "[DB-01 V03] backup recovery mismatch");
        integrity();
        return loss;
    }

    @Test
    void diagnoseMissingSentinel() throws Exception {
        boolean loss = lostRows();
        if (loss) {
            System.out.println("[DB-01 V01] P0 BLOCK SQLite release. This diagnostic is not release acceptance.");
        }
        if (Boolean.getBoolean("governance.sqlite.release")) {
            System.out.println("[DB-01] release mode active");
            assertFalse(loss, "[DB-01 V01] P0 BLOCK SQLite release: SqliteSchemaInitializer.initSchemaIfEmpty "
            + "changed historical rows after tb_cascade_channel disappeared. Require a data-preserving migration "
            + "or explicit refusal. docs/development/data-rules.md, scripts/governance/data/check.py release");
        }
    }
}
