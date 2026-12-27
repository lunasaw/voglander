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

class EventSubscriptionDeletionSchemaTest {
    private static final String MIGRATION = "1.0.52-event-subscription-deletion";
    private final SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
    private JdbcTemplate db;

    @BeforeEach
    void start(@TempDir Path directory) {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("deletion.db") + "?foreign_keys=on");
        db = new JdbcTemplate(ds);
        ReflectionTestUtils.setField(initializer, "dataSource", ds);
        initializer.initSchemaIfEmpty();
    }

    @Test
    void deletionOrderIsSeparateAndForeignKeysSurviveRestart() {
        assertEquals(1, history());
        assertEquals(List.of("source_id", "sequence_scope", "last_sequence", "last_order_at", "source_version"),
            db.queryForList("SELECT name FROM pragma_table_info('tb_event_subscription_deletion') ORDER BY cid", String.class));
        assertEquals("tb_event_source_state", db.queryForObject(
            "SELECT \"table\" FROM pragma_foreign_key_list('tb_event_subscription_deletion')", String.class));
        assertThrows(DataAccessException.class, () -> db.update(
            "INSERT INTO tb_event_subscription_deletion VALUES (?, 'scope', '7', NULL, 2)", "a".repeat(32)));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_event_subscription_deletion", Integer.class));
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        assertTrue(db.queryForList("PRAGMA foreign_key_check").isEmpty());
    }

    @Test
    void rollbackOnlyTheUnrecordedStepThenRetryWithoutRestoringAnyMenuGrant() {
        assertEquals(1, history());
        db.execute("DROP TABLE tb_event_subscription_sequence");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?",
            "1.0.54-event-subscription-sequence"));
        db.execute("DROP TABLE tb_event_subscription_clock");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?",
            "1.0.53-event-subscription-clock"));
        db.execute("DROP TABLE tb_event_subscription_deletion");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", MIGRATION);
        db.update("DELETE FROM tb_role_menu WHERE menu_id IN (SELECT id FROM tb_menu WHERE menu_code='DeviceEventList')");
        var prior = db.queryForList("SELECT * FROM tb_role_menu ORDER BY id");
        var base = db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key");
        db.execute("""
            CREATE TRIGGER block_deletion BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.52-event-subscription-deletion'
            BEGIN SELECT RAISE(ABORT, 'injected'); END
            """);
        assertThrows(RuntimeException.class, initializer::initSchemaIfEmpty);
        assertEquals(0, history());
        assertEquals(0, db.queryForObject(
            "SELECT COUNT(*) FROM sqlite_master WHERE name='tb_event_subscription_deletion'", Integer.class));
        assertEquals(base, db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key"));
        db.execute("DROP TRIGGER block_deletion");
        initializer.initSchemaIfEmpty();
        initializer.initSchemaIfEmpty();
        assertEquals(1, history());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, "1.0.53-event-subscription-clock"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_event_subscription_clock", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, "1.0.54-event-subscription-sequence"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_event_subscription_sequence", Integer.class));
        assertEquals(base, db.queryForList(
            "SELECT * FROM schema_migration_history WHERE migration_key NOT IN (?, ?, ?) ORDER BY migration_key",
            MIGRATION, "1.0.53-event-subscription-clock", "1.0.54-event-subscription-sequence"));
        assertEquals(prior, db.queryForList("SELECT * FROM tb_role_menu ORDER BY id"));
        db.execute("DROP TABLE tb_event_subscription_deletion");
        var error = assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(error.getMessage().contains("tb_event_subscription_deletion"), error::getMessage);
        assertEquals(prior, db.queryForList("SELECT * FROM tb_role_menu ORDER BY id"));
    }

    @Test
    void orphanedOrMisshapenSubscriptionContextStopsBoot() {
        assertEquals(1, history());
        db.execute("ALTER TABLE tb_event_subscription_deletion ADD COLUMN unexpected TEXT");
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", MIGRATION);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertEquals(0, history());
        assertEquals(1, db.queryForObject(
            "SELECT COUNT(*) FROM pragma_table_info('tb_event_subscription_deletion') WHERE name='unexpected'", Integer.class));
    }

    @Test
    void allThreeAssetsDefineTheSourceBoundOrderWithoutMutatingExistingTables() throws Exception {
        for (var dialect : List.of("sqlite", "mysql", "postgresql")) {
            var script = Files.readString(Path.of("..", "sql", "migration", dialect, MIGRATION + ".sql"));
            assertTrue(script.contains("CREATE TABLE IF NOT EXISTS tb_event_subscription_deletion"));
            assertTrue(script.contains("PRIMARY KEY (source_id, sequence_scope)"));
            assertTrue(script.contains("UNIQUE (source_id, source_version)"));
            assertTrue(script.contains("REFERENCES tb_event_source_state (source_id)"));
            assertFalse(script.contains("ALTER TABLE"));
            assertFalse(script.contains("DROP TABLE"));
        }
    }

    private int history() {
        return db.queryForObject("SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, MIGRATION);
    }
}
