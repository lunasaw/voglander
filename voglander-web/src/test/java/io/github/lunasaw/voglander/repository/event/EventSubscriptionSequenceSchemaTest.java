package io.github.lunasaw.voglander.repository.event;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;

class EventSubscriptionSequenceSchemaTest {
    private static final String MIGRATION = "1.0.54-event-subscription-sequence";
    private static final String SOURCE = "a".repeat(32);
    private static final String OTHER = "b".repeat(32);
    private static final String TIME = "2026-12-26T00:00:07.000000000Z";
    private static final String INSERT = "INSERT INTO tb_event_subscription_sequence VALUES (?, ?, ?)";
    private final SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
    private JdbcTemplate db;

    @BeforeEach
    void start(@TempDir Path directory) {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("sequence.db") + "?foreign_keys=on");
        db = new JdbcTemplate(ds);
        ReflectionTestUtils.setField(initializer, "dataSource", ds);
        initializer.initSchemaIfEmpty();
    }

    @Test
    void freshSchemaEnforcesSourceScopeAndCanonicalDecimal() {
        assertEquals(1, history());
        assertEquals(List.of("source_id:1:1", "sequence_scope:1:2", "last_sequence:1:0"), db.queryForList(
            "SELECT name||':'||[notnull]||':'||pk FROM pragma_table_xinfo('tb_event_subscription_sequence') ORDER BY cid",
            String.class));
        assertEquals("tb_event_source_state", db.queryForObject("""
            SELECT [table] FROM pragma_foreign_key_list('tb_event_subscription_sequence')
            WHERE [from]='source_id' AND [to]='source_id'
            """, String.class));
        assertThrows(DataAccessException.class, () -> db.update(INSERT, SOURCE, "scope", "1"));
        source(SOURCE, null, null);
        assertEquals(1, db.update(INSERT, SOURCE, "scope", "0"));
        assertEquals(1, db.update(INSERT, SOURCE, "Scope", "1"));
        assertEquals(1, db.update(INSERT, SOURCE, "A".repeat(128), "9".repeat(64)));
        assertThrows(DataAccessException.class, () -> db.update(INSERT, SOURCE, "Scope", "2"));
        for (String scope : List.of("", "  ", "A\0B", "A".repeat(129))) {
            assertThrows(DataAccessException.class, () -> db.update(INSERT, SOURCE, scope, "2"), scope);
        }
        for (String value : List.of("", "00", "01", "+1", "-1", "1.0", "1 ", "2\n", "1\0x", "１", "1".repeat(65))) {
            assertThrows(DataAccessException.class, () -> db.update(INSERT, SOURCE, "bad", value), value);
        }
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM tb_event_subscription_sequence", Integer.class));
        assertTrue(db.queryForList("PRAGMA foreign_key_check").isEmpty());
    }

    @Test
    void upgradeKeepsOnlyProvenOnvifMaximaPerSourceAndExactScope() {
        restorePreviousSchema();
        source(SOURCE, "counter", "9");
        source(OTHER, "counter", "0");
        String largest = "1".repeat(63) + "2";
        event("1", "ACTIVE", "Counter", largest);
        event("2", "UNKNOWN", "Counter", "1".repeat(64));
        event("3", "UNKNOWN", "counter", "10");
        event("4", "UNKNOWN", "prior", "22");
        event("5", "UNKNOWN", "prior", "0033");
        event("6", "UNKNOWN", "invalid", "1x");
        event("7", "ENDED", "Counter", "9".repeat(64));
        event("8", "ENDED", "historical", "99");
        event("9", "UNKNOWN", null, null);
        event("a", "UNKNOWN", "  ", "4");
        event("b", "UNKNOWN", "A\0B", "5");
        db.update("""
            INSERT INTO tb_event_source_state
                (source_id,site_id,protocol,device_id,registration_id,source_fingerprint,source_identity,dedup_strategy,
                 continuity,updated_at)
            VALUES (?,'site','GB28181','camera',?,?,'gb-source','gb1','PULSE',?)
            """, "c".repeat(32), "d".repeat(32), "c".repeat(64), TIME);
        db.update("INSERT INTO tb_event_subscription_deletion VALUES (?, 'counter', '8', NULL, 2)", "c".repeat(32));
        db.update("INSERT INTO tb_event_subscription_deletion VALUES (?, 'Counter', ?, NULL, 2)", SOURCE, "9".repeat(63));
        db.update("INSERT INTO tb_event_subscription_deletion VALUES (?, 'deleted', '5', NULL, 3)", SOURCE);
        db.update("INSERT INTO tb_event_subscription_deletion VALUES (?, '', NULL, ?, 4)", SOURCE, TIME);
        db.update("""
            INSERT INTO tb_event_signal
                (signal_id,source_id,dedup_key,received_at,outcome,detail_cleared_at)
            VALUES (?,?,?,?,'BASELINE',?)
            """, "d".repeat(32), SOURCE, "d".repeat(64), TIME, TIME);
        var sources = db.queryForList("SELECT * FROM tb_event_source_state ORDER BY source_id");
        var events = db.queryForList("SELECT * FROM tb_event ORDER BY event_id");
        var signals = db.queryForList("SELECT * FROM tb_event_signal");
        var deletions = db.queryForList("SELECT * FROM tb_event_subscription_deletion ORDER BY source_id, source_version");

        initializer.initSchemaIfEmpty();
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        assertEquals(List.of(SOURCE + ":Counter:" + largest, SOURCE + ":counter:10", SOURCE + ":deleted:5",
            SOURCE + ":prior:22", OTHER + ":counter:0"), sequences());
        assertEquals(sources, db.queryForList("SELECT * FROM tb_event_source_state ORDER BY source_id"));
        assertEquals(events, db.queryForList("SELECT * FROM tb_event ORDER BY event_id"));
        assertEquals(signals, db.queryForList("SELECT * FROM tb_event_signal"));
        assertEquals(deletions, db.queryForList("SELECT * FROM tb_event_subscription_deletion ORDER BY source_id, source_version"));
        assertTrue(db.queryForList("PRAGMA foreign_key_check").isEmpty());
    }

    @Test
    void directReplayOnlyFillsMissingPairsAndRestartNeverReimports() {
        source(SOURCE, "counter", "10");
        source(OTHER, "counter", "50");
        db.update(INSERT, SOURCE, "counter", "7");
        initializer.initSchemaIfEmpty();
        assertEquals(List.of(SOURCE + ":counter:7"), sequences());
        var script = new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/" + MIGRATION + ".sql"));
        script.execute(db.getDataSource());
        script.execute(db.getDataSource());
        assertEquals(List.of(SOURCE + ":counter:7", OTHER + ":counter:50"), sequences());
        assertEquals(1, history());
    }

    @Test
    void failedHistoryWriteRollsBackTableAndImportAndRetryPreservesOldRows() {
        restorePreviousSchema();
        source(SOURCE, "scope", "7");
        var source = db.queryForMap("SELECT * FROM tb_event_source_state");
        var previous = db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key");
        db.execute("""
            CREATE TRIGGER block_sequence BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.54-event-subscription-sequence'
            BEGIN SELECT RAISE(ABORT, 'injected'); END
            """);
        assertThrows(RuntimeException.class, initializer::initSchemaIfEmpty);
        assertEquals(0, history());
        assertEquals(0, db.queryForObject(
            "SELECT COUNT(*) FROM sqlite_master WHERE name='tb_event_subscription_sequence'", Integer.class));
        assertEquals(previous, db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key"));
        assertEquals(source, db.queryForMap("SELECT * FROM tb_event_source_state"));
        db.execute("DROP TRIGGER block_sequence");
        initializer.initSchemaIfEmpty();
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        assertEquals(List.of(SOURCE + ":scope:7"), sequences());
        assertEquals(source, db.queryForMap("SELECT * FROM tb_event_source_state"));
        assertEquals(previous, db.queryForList(
            "SELECT * FROM schema_migration_history WHERE migration_key<>? ORDER BY migration_key", MIGRATION));
    }

    @Test
    void refusesDamagedUnrecordedOrMissingSequenceTableWithoutRepair() {
        assertEquals(1, history());
        db.execute("ALTER TABLE tb_event_subscription_sequence ADD COLUMN unexpected TEXT");
        var drift = assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(drift.getMessage().contains("tb_event_subscription_sequence"), drift::getMessage);
        assertEquals(1, db.queryForObject(
            "SELECT COUNT(*) FROM pragma_table_info('tb_event_subscription_sequence') WHERE name='unexpected'", Integer.class));
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?", MIGRATION));
        var orphan = assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(orphan.getMessage().contains(MIGRATION), orphan::getMessage);
        assertEquals(0, history());
        db.update("INSERT INTO schema_migration_history (migration_key, applied_at) VALUES (?, CURRENT_TIMESTAMP)", MIGRATION);
        db.execute("DROP TABLE tb_event_subscription_sequence");
        var missing = assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(missing.getMessage().contains("tb_event_subscription_sequence"), missing::getMessage);
        assertEquals(1, history());
    }

    @Test
    void completedSequenceMigrationCannotSkipItsClockPrerequisite() {
        assertEquals(1, history());
        db.execute("DROP TABLE tb_event_subscription_clock");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?",
            "1.0.53-event-subscription-clock"));
        var error = assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(error.getMessage().contains("1.0.53-event-subscription-clock"), error::getMessage);
        assertEquals(1, history());
        assertEquals(0, db.queryForObject(
            "SELECT COUNT(*) FROM sqlite_master WHERE name='tb_event_subscription_clock'", Integer.class));
    }

    @Test
    void allDialectsRankTextInBinaryOrderWithoutChangingEventTables() throws Exception {
        for (var dialect : List.of("sqlite", "mysql", "postgresql")) {
            var file = Path.of("..", "sql", "migration", dialect, MIGRATION + ".sql");
            assertTrue(Files.isRegularFile(file), dialect);
            String script = Files.readString(file);
            assertTrue(script.contains("CREATE TABLE IF NOT EXISTS tb_event_subscription_sequence"));
            assertTrue(script.contains("PRIMARY KEY (source_id, sequence_scope)"));
            assertTrue(script.contains("REFERENCES tb_event_source_state (source_id)"));
            assertTrue(script.contains("status IN ('ACTIVE', 'UNKNOWN')"));
            assertTrue(script.contains("FROM tb_event_subscription_deletion"));
            assertTrue(script.contains("PARTITION BY source_id, sequence_scope"));
            String collation = switch (dialect) {
                case "mysql" -> "utf8mb4_0900_bin";
                case "postgresql" -> "\"C\"";
                default -> "BINARY";
            };
            String length = dialect.equals("sqlite") ? "length" : "CHAR_LENGTH";
            assertTrue(script.contains("ORDER BY " + length + "(last_sequence) DESC, last_sequence COLLATE " + collation + " DESC"));
            assertTrue(script.contains("present.source_id IS NULL"));
            assertFalse(script.contains("tb_event_signal"));
            assertFalse(script.contains("ALTER TABLE"));
            assertFalse(script.contains("DROP TABLE"));
            assertFalse(script.contains("CAST("));
        }
    }

    private void restorePreviousSchema() {
        assertEquals(1, history());
        db.execute("DROP TABLE tb_event_subscription_sequence");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?", MIGRATION));
    }

    private void source(String id, String scope, String sequence) {
        db.update("""
            INSERT INTO tb_event_source_state
                (source_id,site_id,protocol,device_id,registration_id,source_fingerprint,source_identity,dedup_strategy,
                 continuity,baseline_active,sequence_scope,last_sequence,updated_at)
            VALUES (?,'site','ONVIF','camera',?,?,'identity','id1','LIVE',1,?,?,?)
            """, id, "c".repeat(32), id.repeat(2), scope, sequence, TIME);
    }

    private void event(String id, String status, String scope, String sequence) {
        db.update("""
            INSERT INTO tb_event
                (event_id,source_id,site_id,protocol,device_id,original_type,event_mode,status,revision,received_at,
                 updated_at,sequence_scope,last_sequence,last_order_at)
            VALUES (?,?,'site','ONVIF','camera','Motion','DURATION',?,2,?,?,?,?,?)
            """, id.repeat(32), SOURCE, status, TIME, TIME, scope, sequence, TIME);
    }

    private List<String> sequences() {
        return db.queryForList("""
            SELECT source_id||':'||sequence_scope||':'||last_sequence FROM tb_event_subscription_sequence
            ORDER BY source_id, sequence_scope
            """, String.class);
    }

    private int history() {
        return db.queryForObject("SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, MIGRATION);
    }
}
