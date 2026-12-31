package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * D3 红线测试：校验运行时 SQLite initializer 完整实现全量脚本声明的业务表。
 * <p>
 * 纯单元测试（不起 Spring 上下文）：对一个全新临时 SQLite 文件运行<b>真实</b>的
 * {@link SqliteSchemaInitializer#initSchemaIfEmpty()}（加载 classpath {@code db/voglander-sqlite.sql}），
 * 断言：
 * <ol>
 *   <li>建出全量脚本声明的 {@code tb_} 业务表，包括业务设置；</li>
 *   <li>admin 种子（id=1）存在；</li>
 *   <li>建表后校验生效：sentinel 在但表残缺时 fail-fast，不留隐性坏库；</li>
 *   <li>已初始化库（sentinel 在且表齐全）二次调用直接跳过，幂等。</li>
 * </ol>
 *
 * @author luna
 */
@DisplayName("D3 — SQLite clone-and-run 建表完整性")
class SqliteSchemaInitializerTest {

    private static final String BUSINESS_SETTINGS_TABLE = "tb_business_setting_kv";
    private static final String IPTV_KEY = "1.0.39-iptv-catalog";
    private static final List<String> IPTV_TABLES = List.of(
        "tb_iptv_channel_category", "tb_iptv_channel_language", "tb_iptv_channel",
        "tb_iptv_category", "tb_iptv_language", "tb_iptv_country", "tb_iptv_sync_log");
    private static final String PAIR_KEY = "1.0.38-managed-cascade-pair";
    private static final String PAIR_TABLE = "tb_cascade_media_pair";
    private static final String RECEIVER_TABLE = "tb_cascade_receiver";
    private static final String PUSH_KEY = "1.0.37-push-proxy-insert-token";
    private static final String SUBSCRIPTION_SEQUENCE_KEY = "1.0.54-event-subscription-sequence";
    private static final String EVENT_ADMIN_ACL_KEY = "1.0.56-device-event-admin-acl";
    private static final String LEGACY_PUSH_COLUMNS =
        "id,create_time,update_time,app,stream,dst_url,schema,status,online_status,proxy_key,server_id,enabled,description,extend";
    private Path             dbFile;
    private DataSource       dataSource;

    @BeforeEach
    void setUp() throws IOException {
        dbFile = Files.createTempFile("voglander-schema-init-test-", ".db");
        // 删掉空占位文件，确保是「全新空库」语义（sqlite 会按需重建）
        Files.deleteIfExists(dbFile);

        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath() + "?busy_timeout=10000");
        this.dataSource = ds;
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(dbFile);
        // 清理 WAL/SHM 旁路文件
        Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
        Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
    }

    private SqliteSchemaInitializer newInitializer(DataSource ds) {
        SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", ds);
        return initializer;
    }

    private int countUserTables(DataSource ds) throws Exception {
        return SqliteTestSchema.userTables(ds).size();
    }

    @Test
    void upgradesPreviousCascadeSchemaAndPreservesOfferAndPreparedTicketOnRestart() throws Exception {
        // Construct the previous production schema directly, before applying the new initializer.
        var scripts = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.28-cascade-attempt-fence.sql"));
        scripts.execute(dataSource);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        db.update("INSERT INTO tb_cascade_peer_offer VALUES (?,?,?,?,?)", "attempt","lower","upper","UPPER","owner");
        var offer = db.queryForMap("SELECT * FROM tb_cascade_peer_offer");
        assertTrue(!tableExists(dataSource, "tb_cascade_invite_ticket"));
        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_cascade_invite_ticket", Integer.class));
        db.update("INSERT INTO tb_cascade_invite_ticket VALUES (?,?,?,?,?,?,NULL)",
            "attempt","lower","upper","owner","a".repeat(64),100);
        var ticket = db.queryForMap("SELECT * FROM tb_cascade_invite_ticket");
        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(offer, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));
        assertEquals(ticket, db.queryForMap("SELECT * FROM tb_cascade_invite_ticket"));
    }

    @Test
    void upgradesStreamProxyLifecycleAndPreservesLegacyRowsAndGenerationOnRestart() {
        var db = new JdbcTemplate(dataSource);
        preparePreviousRuntime(db);
        insertPullProxy(db, 7, "pull");
        insertPullProxy(db, 8, "other-pull");
        db.update("INSERT INTO tb_push_proxy (id, app, stream, dst_url) VALUES (?,?,?,?)", 7, "live", "push", "rtmp://push");
        var pullRows = db.queryForList("SELECT * FROM tb_stream_proxy ORDER BY id");
        var pushRows = legacyPushRows(db);
        assertEquals(0, lifecycleHistoryRows(db));

        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(1, lifecycleHistoryRows(db));
        var generations = db.queryForList("SELECT * FROM tb_stream_proxy_lifecycle ORDER BY proxy_id");
        assertEquals(2, generations.size());
        assertTrue(generation(db, 7).matches("[a-f0-9]{32}"));
        assertNotEquals(generation(db, 7), generation(db, 8));

        assertNull(generations.get(0).get("operation_id"));
        assertNull(generations.get(1).get("operation_id"));
        db.update("UPDATE tb_stream_proxy_lifecycle SET generation=?, operation_id=? WHERE proxy_id=7", "D:inflight", "claim");
        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(1, lifecycleHistoryRows(db));
        assertEquals("D:inflight", generation(db, 7));
        assertEquals("claim", operation(db, 7));
        assertEquals(generations.get(1).get("generation"), generation(db, 8));
        assertEquals(pullRows, db.queryForList("SELECT * FROM tb_stream_proxy ORDER BY id"));
        assertEquals(pushRows, legacyPushRows(db));
    }

    @Test
    void tracksDirectStreamProxyRestartAndDeleteReinsertWithoutChangingPublicRow() {
        newInitializer(dataSource).initSchemaIfEmpty();
        var db = new JdbcTemplate(dataSource);
        insertPullProxy(db, 7, "pull");
        var original = db.queryForMap("SELECT * FROM tb_stream_proxy WHERE id=7");
        String initial = generation(db, 7);
        assertNull(operation(db, 7));
        db.update("UPDATE tb_stream_proxy_lifecycle SET operation_id='claim' WHERE proxy_id=7");

        db.update("UPDATE tb_stream_proxy SET extend='callback', update_time='2026-12-15 12:00:01' WHERE id=7");
        assertEquals(initial, generation(db, 7));
        db.update("UPDATE tb_stream_proxy SET online_status=0 WHERE id=7");
        assertEquals(initial, generation(db, 7));
        db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=7");
        String restarted = generation(db, 7);
        assertNotEquals(initial, restarted);
        assertEquals("claim", operation(db, 7));
        db.update("""
            UPDATE tb_stream_proxy SET extend=NULL, update_time='2026-12-15 12:00:00' WHERE id=7
            """);
        assertEquals(original, db.queryForMap("SELECT * FROM tb_stream_proxy WHERE id=7"));
        assertEquals(restarted, generation(db, 7));

        db.update("UPDATE tb_stream_proxy SET id=9 WHERE id=7");
        assertEquals("claim", operation(db, 9));
        assertNotEquals(restarted, generation(db, 9));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_stream_proxy_lifecycle WHERE proxy_id=7", Integer.class));
        db.update("UPDATE tb_stream_proxy SET id=7 WHERE id=9");
        String beforeDelete = generation(db, 7);
        assertEquals("claim", operation(db, 7));
        assertEquals(original, db.queryForMap("SELECT * FROM tb_stream_proxy WHERE id=7"));

        db.update("DELETE FROM tb_stream_proxy WHERE id=7");
        assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_stream_proxy_lifecycle WHERE proxy_id=7", Integer.class));
        insertPullProxy(db, 7, "pull");
        assertEquals(original, db.queryForMap("SELECT * FROM tb_stream_proxy WHERE id=7"));
        assertNotEquals(beforeDelete, generation(db, 7));
        assertNull(operation(db, 7));
    }

    @Test
    void refusesDamagedStreamProxyLifecycleBeforeRepairingIt() {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        insertPullProxy(db, 7, "pull");
        db.update("DELETE FROM tb_stream_proxy_lifecycle WHERE proxy_id=7");
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_stream_proxy_lifecycle", Integer.class));
        db.update("INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation) VALUES (7, ?)", "a".repeat(32));

        db.execute("DROP TRIGGER trg_stream_proxy_lifecycle_update");
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        db.execute("""
            CREATE TRIGGER trg_stream_proxy_lifecycle_update AFTER UPDATE ON tb_stream_proxy
            BEGIN SELECT 1; END;
            """);
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertEquals("a".repeat(32), generation(db, 7));
        assertEquals(1, lifecycleHistoryRows(db));
    }

    @Test
    void addsMonitoringToRecordedRuntimeWithoutChangingHistoryOrExistingRows() throws Exception {
        SqliteTestSchema.prepareLegacy(dataSource);
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        db.execute("DROP TABLE tb_monitoring_metric_snapshot");
        assertEquals(1, db.queryForObject("SELECT count(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, SqliteSchemaContract.RUNTIME_KEY));
        db.update("INSERT INTO tb_cascade_peer_offer VALUES (?,?,?,?,?)", "legacy", "lower", "upper", "UPPER", "owner");
        var offer = db.queryForMap("SELECT * FROM tb_cascade_peer_offer");
        var history = db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key");

        newInitializer(dataSource).initSchemaIfEmpty();
        assertAuthoritySchema("已登记 1.0.35 的旧库升级", SqliteTestSchema.historicalTables());
        assertEquals(offer, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));
        assertEquals(history, db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key"));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_monitoring_metric_snapshot", Integer.class));
        db.update("""
            INSERT INTO tb_monitoring_metric_snapshot (metric_key, state, observed_at, source, dimensions, created_at)
            VALUES ('device.online_rate', 'UNKNOWN', 7, 'device', '{}', '2026-12-29 00:00:00')
            """);
        var snapshot = db.queryForMap("SELECT * FROM tb_monitoring_metric_snapshot");
        var schema = db.queryForList("SELECT type, name, sql FROM sqlite_master ORDER BY type, name");

        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(snapshot, db.queryForMap("SELECT * FROM tb_monitoring_metric_snapshot"));
        assertEquals(offer, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));
        assertEquals(history, db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key"));
        assertEquals(schema, db.queryForList("SELECT type, name, sql FROM sqlite_master ORDER BY type, name"));
    }

    @Test
    void rejectsDamagedMonitoringBeforeTheRuntimeScriptCanRecreateItsIndex() {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        db.execute("DROP INDEX idx_monitoring_snapshot_created_at");
        var schema = db.queryForList("SELECT type, name, sql FROM sqlite_master ORDER BY type, name");

        var error = assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(error.getMessage().contains("tb_monitoring_metric_snapshot.idx_monitoring_snapshot_created_at"),
            error::getMessage);
        assertEquals(schema, db.queryForList("SELECT type, name, sql FROM sqlite_master ORDER BY type, name"));
    }

    @Test
    void missingMonitoringDoesNotExcuseMissingRecordedRuntimeTables() throws Exception {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        db.execute("DROP TABLE tb_monitoring_metric_snapshot");
        db.execute("DROP TABLE tb_cascade_media_lifecycle");

        var error = assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(error.getMessage().contains("tb_cascade_media_lifecycle"), error::getMessage);
        assertTrue(!tableExists(dataSource, "tb_monitoring_metric_snapshot"));
        assertTrue(!tableExists(dataSource, "tb_cascade_media_lifecycle"));
    }

    @Test
    void requiresPreviousRuntimeBeforeAcceptingStreamProxyLifecycle() {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        insertPullProxy(db, 7, "pull");
        String existing = generation(db, 7);
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", SqliteSchemaContract.RUNTIME_KEY);

        var error = assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(error.getMessage().contains(SqliteSchemaContract.RUNTIME_KEY));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, SqliteSchemaContract.RUNTIME_KEY));
        assertEquals(1, lifecycleHistoryRows(db));
        assertEquals(existing, generation(db, 7));
    }

    @Test
    void rollsBackStreamProxyLifecycleTogetherWithFailedHistoryWriteAndRetries() {
        var db = new JdbcTemplate(dataSource);
        preparePreviousRuntime(db);
        insertPullProxy(db, 7, "pull");
        var previous = db.queryForMap("SELECT * FROM tb_stream_proxy WHERE id=7");
        db.execute("""
            CREATE TRIGGER fail_stream_proxy_lifecycle_history BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.36-stream-proxy-lifecycle'
            BEGIN SELECT RAISE(ABORT, 'injected history write failure'); END;
            """);
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertEquals(0, lifecycleHistoryRows(db));
        assertEquals(0, db.queryForObject("""
            SELECT count(*) FROM sqlite_master WHERE name LIKE '%stream_proxy_lifecycle%'
              AND type IN ('table','trigger') AND name <> 'fail_stream_proxy_lifecycle_history'
            """, Integer.class));
        assertEquals(previous, db.queryForMap("SELECT * FROM tb_stream_proxy WHERE id=7"));

        db.execute("DROP TRIGGER fail_stream_proxy_lifecycle_history");
        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(1, lifecycleHistoryRows(db));
        assertTrue(generation(db, 7).matches("[a-f0-9]{32}"));
        assertEquals(previous, db.queryForMap("SELECT * FROM tb_stream_proxy WHERE id=7"));
    }

    @Test
    void upgradesPushProxyTokensAndPreservesAllLegacyFields() {
        var db = new JdbcTemplate(dataSource);
        preparePreviousPushSchema(db);
        insertPushProxy(db, 7, "same");
        insertPushProxy(db, 8, "other");
        var oldRows = legacyPushRows(db);
        var oldSequence = db.queryForMap("SELECT * FROM sqlite_sequence WHERE name='tb_push_proxy'");
        var oldIndexes = db.queryForList("SELECT name FROM pragma_index_list('tb_push_proxy') ORDER BY name");

        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(1, pushHistoryRows(db));
        String token = pushToken(db, 7);
        assertTrue(token.matches("[a-f0-9]{32}"));
        assertNotEquals(token, pushToken(db, 8));
        assertEquals(oldRows, legacyPushRows(db));
        assertEquals(oldSequence, db.queryForMap("SELECT * FROM sqlite_sequence WHERE name='tb_push_proxy'"));
        assertEquals(oldIndexes, db.queryForList("""
            SELECT name FROM pragma_index_list('tb_push_proxy') WHERE name <> 'uk_push_proxy_insert_token' ORDER BY name
            """));
        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(1, pushHistoryRows(db));
        assertEquals(token, pushToken(db, 7));
        assertEquals(oldRows, legacyPushRows(db));
    }

    @Test
    void allocatesPushTokensForOldInsertsAndReplacementWithoutAllowingForgery() {
        newInitializer(dataSource).initSchemaIfEmpty();
        var db = new JdbcTemplate(dataSource);
        insertPushProxy(db, 7, "same");
        insertPushProxy(db, 8, "other");
        String original = pushToken(db, 7);
        String other = pushToken(db, 8);
        var originalRows = legacyPushRows(db);

        db.update("""
            INSERT OR REPLACE INTO tb_push_proxy (""" + LEGACY_PUSH_COLUMNS + ") SELECT "
            + LEGACY_PUSH_COLUMNS + " FROM tb_push_proxy WHERE id=7");
        String replacement = pushToken(db, 7);
        assertNotEquals(original, replacement);
        assertEquals(originalRows, legacyPushRows(db));
        assertEquals(other, pushToken(db, 8));

        assertThrows(DataAccessException.class, () -> db.update("""
            INSERT OR REPLACE INTO tb_push_proxy (id, app, stream, dst_url, insert_token)
            VALUES (7, 'live', 'same', 'rtmp://push', ?)
            """, other));
        assertEquals(originalRows, legacyPushRows(db));
        assertEquals(replacement, pushToken(db, 7));
        assertEquals(other, pushToken(db, 8));
        assertThrows(DataAccessException.class,
            () -> db.update("UPDATE OR IGNORE tb_push_proxy SET insert_token=? WHERE id=7", original));
        assertThrows(DataAccessException.class,
            () -> db.update("UPDATE tb_push_proxy SET insert_token='' WHERE id=7"));

        db.update("""
            INSERT INTO tb_push_proxy (id, app, stream, dst_url) VALUES (7, 'live', 'same', 'rtmp://push')
            ON CONFLICT (id) DO UPDATE SET online_status=0
            """);
        db.update("UPDATE tb_push_proxy SET insert_token=insert_token WHERE id=7");
        assertEquals(0, db.queryForObject("SELECT online_status FROM tb_push_proxy WHERE id=7", Integer.class));
        assertEquals(replacement, pushToken(db, 7));
        db.update("DELETE FROM tb_push_proxy WHERE id=7");
        insertPushProxy(db, 7, "same");
        assertNotEquals(replacement, pushToken(db, 7));
        assertEquals(originalRows, legacyPushRows(db));
        assertEquals(other, pushToken(db, 8));
        assertEquals(0, db.update("""
            INSERT OR IGNORE INTO tb_push_proxy (app, stream, dst_url) VALUES ('live', 'same', 'rtmp://push')
            """));
        assertEquals(2, db.update("""
            INSERT OR REPLACE INTO tb_push_proxy (app, stream, dst_url)
            VALUES ('live',?,'rtmp://push'), ('live',?,'rtmp://push')
            """, "auto1", "auto2"));
        assertEquals(4, db.queryForObject("SELECT count(DISTINCT insert_token) FROM tb_push_proxy", Integer.class));
        assertEquals(2, db.queryForObject("SELECT count(*) FROM tb_push_proxy WHERE id>8", Integer.class));
    }

    @Test
    void rejectsDamagedPushTokenIndexTriggerAndRows() {
        newInitializer(dataSource).initSchemaIfEmpty();
        var db = new JdbcTemplate(dataSource);
        insertPushProxy(db, 7, "same");
        String original = pushToken(db, 7);
        db.execute("DROP INDEX uk_push_proxy_insert_token");
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        db.execute("CREATE INDEX uk_push_proxy_insert_token ON tb_push_proxy (insert_token)");
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        db.execute("DROP INDEX uk_push_proxy_insert_token");
        db.execute("CREATE UNIQUE INDEX uk_push_proxy_insert_token ON tb_push_proxy (insert_token)");
        String updateTrigger = db.queryForObject("""
            SELECT sql FROM sqlite_master WHERE name='trg_push_proxy_insert_token_guard_update'
            """, String.class);
        db.execute("DROP TRIGGER trg_push_proxy_insert_token_guard_update");
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        db.execute("""
            CREATE TRIGGER trg_push_proxy_insert_token_guard_update BEFORE UPDATE ON tb_push_proxy
            BEGIN SELECT 1; END;
            """);
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertEquals(original, pushToken(db, 7));
        db.execute("DROP TRIGGER trg_push_proxy_insert_token_guard_update");
        db.update("UPDATE tb_push_proxy SET insert_token='' WHERE id=7");
        db.execute(updateTrigger);
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertEquals("", pushToken(db, 7));
        assertEquals(1, pushHistoryRows(db));
    }

    @Test
    void rollsBackPushMigrationWhenHistoryWriteFailsAndReopensCleanly() {
        var db = new JdbcTemplate(dataSource);
        preparePreviousPushSchema(db);
        insertPushProxy(db, 7, "same");
        var oldRows = legacyPushRows(db);
        db.execute("""
            CREATE TRIGGER fail_push_history BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.37-push-proxy-insert-token'
            BEGIN SELECT RAISE(ABORT, 'injected history write failure'); END;
            """);
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertEquals(0, pushHistoryRows(db));
        assertEquals(0, db.queryForObject("""
            SELECT count(*) FROM pragma_table_xinfo('tb_push_proxy') WHERE name='insert_token'
            """, Integer.class));
        assertEquals(0, db.queryForObject("""
            SELECT count(*) FROM sqlite_master WHERE name LIKE '%push_proxy_insert_token%'
            """, Integer.class));
        assertEquals(oldRows, legacyPushRows(db));
        db.execute("DROP TRIGGER fail_push_history");
        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(1, pushHistoryRows(db));
        assertEquals(oldRows, legacyPushRows(db));
        assertTrue(pushToken(db, 7).matches("[a-f0-9]{32}"));
    }

    @Test
    void restoresVerifiedRollbackRecordWithoutReassigningTokens() {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        insertPushProxy(db, 7, "same");
        String initialToken = pushToken(db, 7);
        String appliedAt = db.queryForObject(
            "SELECT applied_at FROM schema_migration_history WHERE migration_key=?", String.class, PUSH_KEY);

        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", PUSH_KEY);
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertEquals(initialToken, pushToken(db, 7));
        db.update("INSERT INTO schema_migration_history (migration_key, applied_at) VALUES (?,?)", PUSH_KEY, appliedAt);
        db.execute("""
            CREATE TABLE schema_migration_rollback (migration_key TEXT PRIMARY KEY, applied_at TEXT NOT NULL)
            """);
        db.update("""
            INSERT INTO schema_migration_rollback (migration_key, applied_at)
            SELECT migration_key, applied_at FROM schema_migration_history WHERE migration_key=?
            """, PUSH_KEY);
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", PUSH_KEY);

        db.update("DELETE FROM tb_push_proxy WHERE id=7");
        insertPushProxy(db, 7, "same");
        String replacement = pushToken(db, 7);
        assertNotEquals(initialToken, replacement);
        db.update("UPDATE tb_push_proxy SET schema='rtsp', online_status=0 WHERE id=7");
        var rowsDuringRollback = legacyPushRows(db);

        db.execute("DROP INDEX uk_push_proxy_insert_token");
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertEquals(0, pushHistoryRows(db));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM schema_migration_rollback", Integer.class));
        db.execute("CREATE UNIQUE INDEX uk_push_proxy_insert_token ON tb_push_proxy (insert_token)");

        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(1, pushHistoryRows(db));
        assertEquals(appliedAt, db.queryForObject(
            "SELECT applied_at FROM schema_migration_history WHERE migration_key=?", String.class, PUSH_KEY));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM schema_migration_rollback", Integer.class));
        assertEquals(rowsDuringRollback, legacyPushRows(db));
        assertEquals(replacement, pushToken(db, 7));
    }

    @Test
    void managedPairUpgradeIsAtomicAndRefusesMissingTableOnRestart() throws Exception {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        assertTrue(tableExists(dataSource, PAIR_TABLE));
        assertTrue(tableExists(dataSource, RECEIVER_TABLE));
        removePairMigration(db);
        db.update("INSERT INTO tb_cascade_peer_offer VALUES (?,?,?,?,?)", "legacy","lower","upper","UPPER","owner");
        var offer = db.queryForMap("SELECT * FROM tb_cascade_peer_offer");
        var history = db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key");
        db.execute("""
            CREATE TRIGGER fail_pair_history BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.38-managed-cascade-pair'
            BEGIN SELECT RAISE(ABORT, 'injected history write failure'); END;
            """);
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(!tableExists(dataSource, PAIR_TABLE));
        assertTrue(!tableExists(dataSource, RECEIVER_TABLE));
        assertEquals(history, db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key"));
        db.execute("DROP TRIGGER fail_pair_history");
        newInitializer(dataSource).initSchemaIfEmpty();
        newInitializer(dataSource).initSchemaIfEmpty();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_cascade_media_pair", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?", Integer.class, PAIR_KEY));
        db.execute("DROP TABLE tb_cascade_media_pair");
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(!tableExists(dataSource, PAIR_TABLE));
        assertEquals(offer, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));
    }

    @Test
    void missingManagedReceiverTableRefusesRestartWithoutLosingPairs() throws Exception {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        db.execute("DROP TABLE tb_cascade_receiver");
        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(tableExists(dataSource, PAIR_TABLE));
        assertTrue(!tableExists(dataSource, RECEIVER_TABLE));
    }

    @Test
    void iptvCatalogUpgradeIsAtomicAndPreservesExistingRows() throws Exception {
        var db = new JdbcTemplate(dataSource);
        var initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();
        for (String table : IPTV_TABLES) assertTrue(tableExists(dataSource, table), table);
        removeIptvMigration(db);
        db.update("INSERT INTO tb_cascade_peer_offer VALUES (?,?,?,?,?)", "legacy", "lower", "upper", "UPPER", "owner");
        var existing = db.queryForMap("SELECT * FROM tb_cascade_peer_offer");
        db.execute("""
            CREATE TRIGGER fail_iptv_history BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.39-iptv-catalog'
            BEGIN SELECT RAISE(ABORT, 'injected history write failure'); END;
            """);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        for (String table : IPTV_TABLES) assertTrue(!tableExists(dataSource, table), table);
        db.execute("DROP TRIGGER fail_iptv_history");
        initializer.initSchemaIfEmpty();
        db.update("INSERT INTO tb_iptv_category (category_id, name) VALUES (?, ?)", "news", "News");
        var rows = db.queryForList("SELECT * FROM tb_iptv_category");
        initializer.initSchemaIfEmpty();
        assertEquals(existing, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));
        assertEquals(rows, db.queryForList("SELECT * FROM tb_iptv_category"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?", Integer.class, IPTV_KEY));
    }

    @Test
    void rejectsWeakenedIptvCheckWithoutRepair() {
        var db = new JdbcTemplate(dataSource);
        var initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();
        String definition = "SELECT sql FROM sqlite_master WHERE type='table' AND name='tb_iptv_channel'";
        String ddl = db.queryForObject(definition, String.class);
        var indexes = db.queryForList("""
            SELECT sql FROM sqlite_master WHERE type='index' AND tbl_name='tb_iptv_channel' AND sql IS NOT NULL
            """, String.class);
        String changed = ddl.replace("length(channel_id)>0", "length(channel_id)>=0");
        assertTrue(!changed.equals(ddl));
        db.execute("DROP TABLE tb_iptv_channel");
        db.execute(changed);
        indexes.forEach(db::execute);

        var failure = assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(failure.getMessage().contains("约束 tb_iptv_channel"), failure::getMessage);
        assertEquals(changed, db.queryForObject(definition, String.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?", Integer.class, IPTV_KEY));
    }

    @Test
    void rejectsIncompleteIptvCatalogAndMissingVersionWithoutRepair() throws Exception {
        var db = new JdbcTemplate(dataSource);
        var initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();
        assertTrue(tableExists(dataSource, "tb_iptv_channel"));
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", IPTV_KEY);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        db.update("INSERT INTO schema_migration_history(migration_key, applied_at) VALUES (?, CURRENT_TIMESTAMP)", IPTV_KEY);
        db.execute("DROP INDEX idx_iptv_category_channel");
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM sqlite_master WHERE name='idx_iptv_category_channel'", Integer.class));
        db.execute("DROP TABLE tb_iptv_sync_log");
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(!tableExists(dataSource, "tb_iptv_sync_log"));
    }

    private static final String EVENT_PREREQUISITES_KEY = "1.0.48-event-platform-prerequisites";
    private static final List<String> EVENT_PREREQUISITES_TABLES = List.of(
        "tb_event_resource_acl", "tb_channel_registration_identity", "tb_device_registration_identity");

    @Test
    void eventPrerequisitesUpgradeIsAtomicAndRollsBackOnHistoryFailure() throws Exception {
        var db = new JdbcTemplate(dataSource);
        var initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();
        for (String table : EVENT_PREREQUISITES_TABLES) {
            assertTrue(tableExists(dataSource, table), table);
        }
        removeEventPrerequisitesMigration(db);
        db.update("INSERT INTO tb_cascade_peer_offer VALUES (?,?,?,?,?)", "legacy", "lower", "upper", "UPPER", "owner");
        var existing = db.queryForMap("SELECT * FROM tb_cascade_peer_offer");

        db.execute("""
            CREATE TRIGGER fail_event_prereq_history BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.48-event-platform-prerequisites'
            BEGIN SELECT RAISE(ABORT, 'injected history write failure'); END;
            """);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        for (String table : EVENT_PREREQUISITES_TABLES) {
            assertTrue(!tableExists(dataSource, table), table);
        }
        assertEquals(0, db.queryForObject(
            "SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, EVENT_PREREQUISITES_KEY));
        assertEquals(existing, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));

        db.execute("DROP TRIGGER fail_event_prereq_history");
        initializer.initSchemaIfEmpty();
        initializer.initSchemaIfEmpty();
        for (String table : EVENT_PREREQUISITES_TABLES) {
            assertTrue(tableExists(dataSource, table), table);
        }
        assertEquals(1, db.queryForObject(
            "SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, EVENT_PREREQUISITES_KEY));
        // Generated STORED columns must be visible via pragma_table_xinfo.
        assertEquals(1, db.queryForObject(
            "SELECT COUNT(*) FROM pragma_table_xinfo('tb_device_registration_identity') WHERE name='active_slot' AND hidden=3",
            Integer.class));
        assertEquals(2, db.queryForObject(
            "SELECT COUNT(*) FROM pragma_table_xinfo('tb_event_resource_acl') WHERE name IN ('registration_ref','channel_registration_ref') AND hidden=3",
            Integer.class));
        assertEquals(existing, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));
    }

    @Test
    void rejectsDamagedEventPrerequisitesTableCheckAndMissingHistory() throws Exception {
        var db = new JdbcTemplate(dataSource);
        var initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();

        // Missing history key must fail without repairing.
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", EVENT_PREREQUISITES_KEY);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        db.update("INSERT INTO schema_migration_history(migration_key, applied_at) VALUES (?, CURRENT_TIMESTAMP)",
            EVENT_PREREQUISITES_KEY);

        // Weakened CHECK constraint on tb_device_registration_identity must fail without repairing.
        String definition = "SELECT sql FROM sqlite_master WHERE type='table' AND name='tb_device_registration_identity'";
        String ddl = db.queryForObject(definition, String.class);
        String weakened = ddl.replace("auth_version >= 1", "auth_version >= 0");
        assertNotEquals(ddl, weakened);
        db.execute("DROP TABLE tb_channel_registration_identity");
        db.execute("DROP TABLE tb_device_registration_identity");
        db.execute(weakened);
        db.execute("CREATE INDEX ix_dri_lookup ON tb_device_registration_identity (site_id, protocol, device_id, status)");
        var failure = assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(failure.getMessage().contains("tb_device_registration_identity"), failure::getMessage);
        assertEquals(weakened, db.queryForObject(definition, String.class));
    }

    private static final String DEVICE_EVENTS_KEY = "1.0.49-device-events";
    private static final List<String> DEVICE_EVENTS_TABLES = List.of(
        "tb_event_signal", "tb_event", "tb_event_source_state");

    @Test
    void deviceEventsUpgradeIsAtomicAndRollsBackOnHistoryFailure() throws Exception {
        var db = new JdbcTemplate(dataSource);
        var initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();
        for (String table : DEVICE_EVENTS_TABLES) {
            assertTrue(tableExists(dataSource, table), table);
        }
        removeDeviceEventsMigration(db);
        db.update("INSERT INTO tb_cascade_peer_offer VALUES (?,?,?,?,?)", "legacy", "lower", "upper", "UPPER", "owner");
        var existing = db.queryForMap("SELECT * FROM tb_cascade_peer_offer");

        db.execute("""
            CREATE TRIGGER fail_device_events_history BEFORE INSERT ON schema_migration_history
            WHEN NEW.migration_key='1.0.49-device-events'
            BEGIN SELECT RAISE(ABORT, 'injected history write failure'); END;
            """);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        for (String table : DEVICE_EVENTS_TABLES) {
            assertTrue(!tableExists(dataSource, table), table);
        }
        assertEquals(0, db.queryForObject(
            "SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, DEVICE_EVENTS_KEY));
        assertEquals(existing, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));

        db.execute("DROP TRIGGER fail_device_events_history");
        initializer.initSchemaIfEmpty();
        initializer.initSchemaIfEmpty();
        for (String table : DEVICE_EVENTS_TABLES) {
            assertTrue(tableExists(dataSource, table), table);
        }
        assertEquals(1, db.queryForObject(
            "SELECT COUNT(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, DEVICE_EVENTS_KEY));
        // Verify all 4 STORED generated columns via pragma_table_xinfo (hidden=3).
        assertEquals(1, db.queryForObject(
            "SELECT COUNT(*) FROM pragma_table_xinfo('tb_event_source_state') WHERE name='channel_ref' AND hidden=3",
            Integer.class));
        assertEquals(3, db.queryForObject(
            "SELECT COUNT(*) FROM pragma_table_xinfo('tb_event') WHERE name IN ('channel_ref','active_slot','search_at') AND hidden=3",
            Integer.class));
        assertEquals(existing, db.queryForMap("SELECT * FROM tb_cascade_peer_offer"));
    }

    @Test
    void pendingSequenceRequiresIntactRecordedAdminAclBeforeAnyMigration() throws Exception {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        db.execute("DROP TABLE tb_event_subscription_sequence");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?", SUBSCRIPTION_SEQUENCE_KEY));
        db.execute("DROP TRIGGER trg_event_admin_acl_after_role_insert");
        // Detect a late rejection even if the transaction would roll back all writes.
        db.execute("""
            CREATE TRIGGER reject_migration BEFORE INSERT ON schema_migration_history
            BEGIN SELECT RAISE(ABORT, 'unexpected migration before checking ACL'); END
            """);
        var history = db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key");

        var error = assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(error.getMessage().contains("管理员默认授权触发器"), error::getMessage);
        assertTrue(!tableExists(dataSource, "tb_event_subscription_sequence"));
        assertEquals(history, db.queryForList("SELECT * FROM schema_migration_history ORDER BY migration_key"));
    }

    @Test
    void onlyRebuildsPendingSequenceWhenBothTableAndRecordAreAbsent() throws Exception {
        var db = new JdbcTemplate(dataSource);
        newInitializer(dataSource).initSchemaIfEmpty();
        var acl = db.queryForMap("SELECT * FROM schema_migration_history WHERE migration_key=?", EVENT_ADMIN_ACL_KEY);
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key=?", SUBSCRIPTION_SEQUENCE_KEY));
        var orphan = assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(orphan.getMessage().contains(SUBSCRIPTION_SEQUENCE_KEY), orphan::getMessage);

        db.execute("DROP TABLE tb_event_subscription_sequence");
        newInitializer(dataSource).initSchemaIfEmpty();
        assertTrue(tableExists(dataSource, "tb_event_subscription_sequence"));
        assertEquals(acl, db.queryForMap("SELECT * FROM schema_migration_history WHERE migration_key=?", EVENT_ADMIN_ACL_KEY));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, SUBSCRIPTION_SEQUENCE_KEY));

        db.execute("DROP TABLE tb_event_subscription_sequence");
        var missing = assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());
        assertTrue(missing.getMessage().contains("tb_event_subscription_sequence"), missing::getMessage);
        assertTrue(!tableExists(dataSource, "tb_event_subscription_sequence"));
    }

    @Test
    void grantsSystemAdministratorSiteAccessForExistingAndNewRegistrations() throws Exception {
        var db = new JdbcTemplate(dataSource);
        var initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();

        assertEquals(1, db.queryForObject(
            "SELECT count(*) FROM schema_migration_history WHERE migration_key=?",
            Integer.class, EVENT_ADMIN_ACL_KEY));
        assertEquals(0, db.queryForObject(
            "SELECT count(*) FROM tb_event_resource_acl WHERE principal_type='ROLE' AND site_id='site-a'",
            Integer.class));

        String timestamp = "2026-01-01T00:00:00.000000000Z";
        db.update("""
            INSERT INTO tb_device_registration_identity (
                registration_id, site_id, protocol, device_id, endpoint_fingerprint,
                status, auth_version, created_at, updated_at
            ) VALUES (?, 'site-a', 'GB28181', 'device-a', ?, 'ACTIVE', 1, ?, ?)
            """, "a".repeat(32), "b".repeat(64), timestamp, timestamp);

        assertEquals(1, db.queryForObject("""
            SELECT count(*) FROM tb_event_resource_acl
            WHERE principal_type='ROLE' AND principal_id=(SELECT id FROM tb_role WHERE role_name='系统管理员')
              AND site_id='site-a' AND scope_type='SITE' AND effect='ALLOW'
            """, Integer.class));

        initializer.initSchemaIfEmpty();
        assertEquals(1, db.queryForObject("""
            SELECT count(*) FROM tb_event_resource_acl
            WHERE principal_type='ROLE' AND principal_id=(SELECT id FROM tb_role WHERE role_name='系统管理员')
              AND site_id='site-a' AND scope_type='SITE'
            """, Integer.class));

        db.update("UPDATE tb_event_resource_acl SET effect='DENY' WHERE site_id='site-a'");
        db.execute("DROP TRIGGER trg_event_admin_acl_after_registration_insert");
        db.execute("DROP TRIGGER trg_event_admin_acl_after_role_insert");
        db.execute("DROP TRIGGER trg_event_admin_acl_after_role_enable");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", EVENT_ADMIN_ACL_KEY);
        initializer.initSchemaIfEmpty();
        assertEquals("DENY", db.queryForObject("""
            SELECT effect FROM tb_event_resource_acl
            WHERE principal_type='ROLE' AND principal_id=(SELECT id FROM tb_role WHERE role_name='系统管理员')
              AND site_id='site-a' AND scope_type='SITE'
            """, String.class));
    }

    @Test
    void rejectsDamagedDeviceEventsTableCheckAndMissingHistory() throws Exception {
        var db = new JdbcTemplate(dataSource);
        var initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();

        // Missing history key must fail without repairing.
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", DEVICE_EVENTS_KEY);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        db.update("INSERT INTO schema_migration_history(migration_key, applied_at) VALUES (?, CURRENT_TIMESTAMP)",
            DEVICE_EVENTS_KEY);

        // Weakened CHECK constraint on tb_event_signal must fail without repairing.
        String definition = "SELECT sql FROM sqlite_master WHERE type='table' AND name='tb_event_signal'";
        String ddl = db.queryForObject(definition, String.class);
        String weakened = ddl.replace("detail_cleared_at >= received_at", "detail_cleared_at IS NOT NULL");
        assertNotEquals(ddl, weakened);
        db.execute("DROP TABLE tb_event_signal");
        db.execute(weakened);
        db.execute("CREATE INDEX ix_sg_event ON tb_event_signal (source_id, event_id, event_revision)");
        db.execute("CREATE INDEX ix_sg_retention ON tb_event_signal (detail_cleared_at, received_at, signal_id)");
        var failure = assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty);
        assertTrue(failure.getMessage().contains("tb_event_signal"), failure::getMessage);
        assertEquals(weakened, db.queryForObject(definition, String.class));
    }

    private static void removeDeviceEventsMigration(JdbcTemplate db) {
        // The admin ACL migration installs triggers on the prerequisite tables. Remove its
        // owned objects before dropping those tables so this synthetic pre-release fixture
        // remains a valid SQLite schema and can be rebuilt by the initializer.
        db.execute("DROP TRIGGER IF EXISTS trg_event_admin_acl_after_registration_insert");
        db.execute("DROP TRIGGER IF EXISTS trg_event_admin_acl_after_role_insert");
        db.execute("DROP TRIGGER IF EXISTS trg_event_admin_acl_after_role_enable");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", EVENT_ADMIN_ACL_KEY);
        db.execute("DROP TABLE IF EXISTS tb_event_subscription_sequence");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", SUBSCRIPTION_SEQUENCE_KEY);
        db.execute("DROP TABLE IF EXISTS tb_event_subscription_clock");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", "1.0.53-event-subscription-clock");
        db.execute("DROP TABLE IF EXISTS tb_event_subscription_deletion");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", "1.0.52-event-subscription-deletion");
        db.execute("DROP TABLE IF EXISTS tb_event_subscription_lease");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", "1.0.51-event-subscription-lease");
        for (String table : DEVICE_EVENTS_TABLES) {
            db.execute("DROP TABLE IF EXISTS " + table);
        }
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", DEVICE_EVENTS_KEY);
    }

    private static void removeEventPrerequisitesMigration(JdbcTemplate db) {
        removeDeviceEventsMigration(db);
        for (String table : EVENT_PREREQUISITES_TABLES) {
            db.execute("DROP TABLE IF EXISTS " + table);
        }
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", EVENT_PREREQUISITES_KEY);
    }

    private static void removeIptvMigration(JdbcTemplate db) {
        removeEventPrerequisitesMigration(db);
        db.execute("DROP TABLE IF EXISTS tb_recording_storage");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", "1.0.46-recording-storage");
        db.execute("DROP TABLE IF EXISTS tb_recording_run");
        db.execute("DROP TABLE IF EXISTS tb_recording_plan");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", "1.0.45-recording-plans");
        db.execute("DROP TABLE IF EXISTS tb_recording_archive_scan");
        db.execute("DROP TABLE IF EXISTS tb_recording_archive");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", "1.0.44-recording-archives");
        db.execute("DROP TABLE IF EXISTS tb_device_export");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", "1.0.40-device-export");
        for (String table : IPTV_TABLES) db.execute("DROP TABLE IF EXISTS " + table);
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", IPTV_KEY);
    }

    private static void removePairMigration(JdbcTemplate db) {
        removeIptvMigration(db);
        db.execute("DROP TABLE IF EXISTS tb_cascade_receiver");
        db.execute("DROP TABLE IF EXISTS tb_cascade_media_pair");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", PAIR_KEY);
    }

    private void preparePreviousPushSchema(JdbcTemplate db) {
        newInitializer(dataSource).initSchemaIfEmpty();
        removePairMigration(db);
        db.execute("DROP TRIGGER IF EXISTS trg_push_proxy_insert_token_guard_insert");
        db.execute("DROP TRIGGER IF EXISTS trg_push_proxy_insert_token_guard_update");
        db.execute("DROP TRIGGER IF EXISTS trg_push_proxy_insert_token_assign");
        db.execute("DROP INDEX IF EXISTS uk_push_proxy_insert_token");
        if (pushHistoryRows(db) != 0) db.execute("ALTER TABLE tb_push_proxy DROP COLUMN insert_token");
        db.update("DELETE FROM schema_migration_history WHERE migration_key=?", PUSH_KEY);
    }

    private static void insertPushProxy(JdbcTemplate db, long id, String stream) {
        db.update("""
            INSERT INTO tb_push_proxy
                (id, app, stream, dst_url, schema, proxy_key, server_id, online_status, create_time, update_time, description, extend)
            VALUES (?, 'live', ?, 'rtmp://push', 'rtmp', 'same-key', 'same-node', 1,
                '2026-12-15 12:00:00', '2026-12-15 12:00:00', '说明', NULL)
            """, id, stream);
    }

    private static List<Map<String, Object>> legacyPushRows(JdbcTemplate db) {
        return db.queryForList("SELECT " + LEGACY_PUSH_COLUMNS + " FROM tb_push_proxy ORDER BY id");
    }

    private static String pushToken(JdbcTemplate db, long id) {
        return db.queryForObject("SELECT insert_token FROM tb_push_proxy WHERE id=?", String.class, id);
    }

    private static int pushHistoryRows(JdbcTemplate db) {
        return db.queryForObject("SELECT count(*) FROM schema_migration_history WHERE migration_key=?", Integer.class, PUSH_KEY);
    }

    private void preparePreviousRuntime(JdbcTemplate db) {
        preparePreviousPushSchema(db);
        // The application owned 1.0.35 tables and history before this migration.
        db.execute("DROP TRIGGER IF EXISTS trg_stream_proxy_lifecycle_insert");
        db.execute("DROP TRIGGER IF EXISTS trg_stream_proxy_lifecycle_delete");
        db.execute("DROP TRIGGER IF EXISTS trg_stream_proxy_lifecycle_update");
        db.execute("DROP TABLE IF EXISTS tb_stream_proxy_lifecycle");
        db.update("DELETE FROM schema_migration_history WHERE migration_key='1.0.36-stream-proxy-lifecycle'");
    }

    private static void insertPullProxy(JdbcTemplate db, long id, String stream) {
        db.update("""
            INSERT INTO tb_stream_proxy (id, app, stream, url, proxy_key, server_id, online_status, create_time, update_time)
            VALUES (?, 'live', ?, 'rtsp://pull', 'same-key', 'same-node', 1, '2026-12-15 12:00:00', '2026-12-15 12:00:00')
            """, id, stream);
    }

    private static String generation(JdbcTemplate db, long id) {
        return db.queryForObject("SELECT generation FROM tb_stream_proxy_lifecycle WHERE proxy_id=?", String.class, id);
    }

    private static String operation(JdbcTemplate db, long id) {
        return db.queryForObject("SELECT operation_id FROM tb_stream_proxy_lifecycle WHERE proxy_id=?", String.class, id);
    }

    private static int lifecycleHistoryRows(JdbcTemplate db) {
        return db.queryForObject("""
            SELECT count(*) FROM schema_migration_history WHERE migration_key='1.0.36-stream-proxy-lifecycle'
            """, Integer.class);
    }

    private void assertAuthoritySchema(String scenario, Set<String> expected) throws Exception {
        Set<String> actual = SqliteTestSchema.userTables(dataSource);
        assertTrue(actual.contains(BUSINESS_SETTINGS_TABLE), scenario + "必须包含业务设置表");
        assertTrue(actual.contains("tb_onvif_network_setting"), scenario + "必须包含 ONVIF 运行设置表");
        assertTrue(actual.contains("tb_cascade_media_lifecycle"), scenario + "必须包含级联媒体生命周期表");
        assertEquals(expected, actual, scenario + "的业务表集合必须匹配权威脚本，防止建表中途中断");
    }

    private boolean tableExists(DataSource ds, String table) throws Exception {
        String sql = "SELECT name FROM sqlite_master WHERE type='table' AND name='" + table + "'";
        try (Connection conn = ds.getConnection();
            Statement stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery(sql)) {
            return rs.next();
        }
    }

    @Test
    @DisplayName("全新空库 → 真实建表流程 → 业务表集合符合权威脚本")
    void freshDb_shouldBuildAuthorityTables() throws Exception {
        newInitializer(dataSource).initSchemaIfEmpty();

        assertAuthoritySchema("全新数据库", SqliteTestSchema.authorityTables());
    }

    @Test
    @DisplayName("全新空库 → 建表序列最后一张 tb_cascade_channel 必须存在")
    void freshDb_shouldBuildLastTable() throws Exception {
        newInitializer(dataSource).initSchemaIfEmpty();

        assertTrue(tableExists(dataSource, "tb_cascade_channel"),
            "建表序列真正最后一张表 tb_cascade_channel 缺失 → 脚本中断");
        assertTrue(tableExists(dataSource, "tb_cascade_platform"),
            "倒数第二张 tb_cascade_platform 缺失 → 脚本中断");
    }

    @Test
    @DisplayName("全新空库 → admin 种子(id=1)与角色映射建成")
    void freshDb_shouldSeedAdmin() throws Exception {
        newInitializer(dataSource).initSchemaIfEmpty();

        try (Connection conn = dataSource.getConnection();
            Statement stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery("SELECT id, username FROM tb_user WHERE username='admin'")) {
            assertTrue(rs.next(), "admin 种子用户应存在");
            assertEquals(1, rs.getInt("id"), "admin 用户 id 应为 1");
        }
    }

    @Test
    @DisplayName("已初始化库（sentinel 在且表齐全）→ 二次调用跳过，幂等")
    void alreadyInitialized_shouldSkip() throws Exception {
        SqliteSchemaInitializer initializer = newInitializer(dataSource);
        initializer.initSchemaIfEmpty();
        int afterFirst = countUserTables(dataSource);

        // 二次调用不应抛异常、不应改变表数
        initializer.initSchemaIfEmpty();
        assertEquals(afterFirst, countUserTables(dataSource), "已初始化库二次调用应幂等跳过");
    }

    @Test
    @DisplayName("半成品坏库（sentinel 在但表残缺）→ fail-fast 抛异常，不静默放过")
    void halfBuiltDb_shouldFailFast() throws Exception {
        // 构造「隐性坏库」：只建出 sentinel(tb_cascade_channel) 但缺其余表
        try (Connection conn = dataSource.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE tb_cascade_channel (id INTEGER PRIMARY KEY)");
        }

        // 既然 sentinel 已在，initSchemaIfEmpty 会校验旧版完整性 → 表数<21 必须 fail-fast
        SqliteSchemaInitializer initializer = newInitializer(dataSource);
        assertThrows(IllegalStateException.class, initializer::initSchemaIfEmpty,
            "sentinel 在但 tb_ 表数<21 的残缺库应 fail-fast，绝不留隐性坏库");
    }

    @Test
    @DisplayName("历史初始化仅留下空的用户表时拒绝启动并保留原结构")
    void oldBrokenStateWithLegacySentinel_shouldRefuseWithoutRebuilding() {
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        db.execute("CREATE TABLE tb_user (id INTEGER PRIMARY KEY, username VARCHAR(64))");
        String schemaQuery = "SELECT type, name, sql FROM sqlite_master ORDER BY type, name";
        var before = db.queryForList(schemaQuery);

        assertThrows(IllegalStateException.class, () -> newInitializer(dataSource).initSchemaIfEmpty());

        assertEquals(before, db.queryForList(schemaQuery));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_user", Integer.class));
    }
}
