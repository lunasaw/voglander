package io.github.lunasaw.voglander.repository.event;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;

class EventSubscriptionLeaseSchemaTest {
    private static final String MIGRATION = "1.0.51-event-subscription-lease";
    private final SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
    private JdbcTemplate db;

    @BeforeEach
    void start(@TempDir Path directory) {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("lease.db") + "?foreign_keys=on");
        db = new JdbcTemplate(ds);
        ReflectionTestUtils.setField(initializer, "dataSource", ds);
        initializer.initSchemaIfEmpty();
    }

    @Test
    void newLeaseTableIsIndependentAndEnforcesIdentityGenerationAndState() {
        assertEquals(1, history());
        var columns = db.queryForList("SELECT name FROM pragma_table_info('tb_event_subscription_lease') ORDER BY cid",
            String.class);
        assertEquals(List.of("site_id", "registration_id", "protocol", "device_id", "holder_node_id",
            "subscription_epoch", "lease_version", "auth_version", "lease_until", "lease_state", "topic_mask",
            "policy_digest", "gap_reason", "updated_at"), columns);
        assertEquals(4, db.queryForObject("SELECT COUNT(*) FROM pragma_foreign_key_list('tb_event_subscription_lease')",
            Integer.class));
        String registration = "a".repeat(32);
        String time = "2026-12-26T00:00:00.000000000Z";
        db.update("""
            INSERT INTO tb_device_registration_identity
            (registration_id,site_id,protocol,device_id,endpoint_fingerprint,status,auth_version,created_at,updated_at)
            VALUES (?,'site','ONVIF','camera',?,'ACTIVE',1,?,?)
            """, registration, "b".repeat(64), time, time);
        String insert = """
            INSERT INTO tb_event_subscription_lease
            VALUES (?,?, 'ONVIF','camera','node',1,1,1,?,'ACTIVE',1,?,NULL,?)
            """;
        assertThrows(DataAccessException.class, () ->
            db.update(insert, "other", registration, time, "a".repeat(64), time));
        assertEquals(1, db.update(insert, "site", registration, time, "a".repeat(64), time));
        assertThrows(DataAccessException.class, () ->
            db.update(insert, "site", registration, time, "a".repeat(64), time));
        for (String invalid : List.of("subscription_epoch=0", "lease_version=0", "auth_version=0", "topic_mask=0",
                "topic_mask=4", "lease_state='GAPPING'", "lease_state='INVALID'", "policy_digest='not-valid'",
                "gap_reason='OFFLINE'", "device_id='unknown'", "lease_until='unbounded'")) {
            assertThrows(DataAccessException.class, () -> db.update("UPDATE tb_event_subscription_lease SET " + invalid), invalid);
        }
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_event_subscription_lease", Integer.class));
        for (String name : List.of("tb_event_source_state", "tb_event", "tb_event_signal")) {
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM " + name, Integer.class));
        }
    }

    @Test
    void crashBeforeHistoryRollsBackThenResumeIsIdempotentAndMissingRecordedTableStopsBoot() {
        assertEquals(1, history());
        var existing = db.queryForList("SELECT id, menu_code FROM tb_menu ORDER BY id");
        db.execute("DROP TABLE tb_event_subscription_lease");
        // Reconstruct the last complete schema before lease installation.
        db.execute("DROP TABLE tb_event_subscription_sequence");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?",
            "1.0.54-event-subscription-sequence"));
        db.execute("DROP TABLE tb_event_subscription_clock");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?",
            "1.0.53-event-subscription-clock"));
        db.execute("DROP TABLE tb_event_subscription_deletion");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?",
            "1.0.52-event-subscription-deletion"));
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", MIGRATION);
        db.execute("""
            CREATE TRIGGER fail_lease_history BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.51-event-subscription-lease'
            BEGIN SELECT RAISE(ABORT, 'interrupted'); END
            """);
        assertThrows(RuntimeException.class, initializer::initSchemaIfEmpty);
        assertEquals(0, history());
        assertEquals(0, db.queryForObject(
            "SELECT COUNT(*) FROM sqlite_master WHERE name='tb_event_subscription_lease'", Integer.class));
        assertEquals(existing, db.queryForList("SELECT id, menu_code FROM tb_menu ORDER BY id"));
        db.execute("DROP TRIGGER fail_lease_history");
        initializer.initSchemaIfEmpty();
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        db.execute("DROP TABLE tb_event_subscription_lease");
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertEquals(existing, db.queryForList("SELECT id, menu_code FROM tb_menu ORDER BY id"));
    }

    @Test
    void allThreeAssetsSpecifyTheSameLeaseContractAndNeverAlterTheEventTables() throws Exception {
        for (var dialect : List.of("sqlite", "mysql", "postgresql")) {
            var script = Files.readString(Path.of("..", "sql", "migration", dialect, MIGRATION + ".sql"));
            assertTrue(script.contains("CREATE TABLE IF NOT EXISTS tb_event_subscription_lease"));
            assertTrue(script.contains("PRIMARY KEY (site_id, registration_id)"));
            assertTrue(script.contains("REFERENCES tb_device_registration_identity"));
            assertTrue(script.contains("ix_subscription_recovery"));
            assertFalse(script.contains("ALTER TABLE"));
            assertFalse(script.contains("DROP TABLE"));
        }
    }

    private int history() {
        return db.queryForObject("SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, MIGRATION);
    }
}
