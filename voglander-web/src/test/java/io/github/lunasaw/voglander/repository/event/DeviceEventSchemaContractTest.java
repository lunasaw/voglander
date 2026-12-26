package io.github.lunasaw.voglander.repository.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;

import com.baomidou.mybatisplus.annotation.DbType;

import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ChannelScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ScopeMode;
import io.github.lunasaw.voglander.repository.config.SqliteForeignKeys;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventPageQuery;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventPageSlice;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSignalRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSourceStateRow;

@DisplayName("PR-3 D01 — DeviceEvent 68列三表契约、SQLite外键强制与授权分页查询")
class DeviceEventSchemaContractTest {

    private static final String SITE_A = "site-shanghai-01";
    private static final String SITE_B = "site-beijing-02";
    private static final String T0 = "2026-12-25T10:00:00.000000000Z";
    private static final String T1 = "2026-12-25T10:00:01.000000000Z";
    private static final String T2 = "2026-12-25T10:00:02.000000000Z";
    private static final String GB_ORIGINAL = "GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2";
    private static final String ONVIF_ORIGINAL = "ONVIF/http://www.onvif.org/ver10/topics/RuleEngine/CellMotionDetector/Motion";

    @TempDir
    Path tempDir;

    private DriverManagerDataSource rawDataSource;
    private JdbcTemplate jdbc;
    private DeviceEventStore store;

    @BeforeEach
    void setUp() {
        // Deliberately omit ?foreign_keys=on from JDBC URL to prove runtime enforcement does not rely on URL params.
        rawDataSource = new DriverManagerDataSource();
        rawDataSource.setDriverClassName("org.sqlite.JDBC");
        rawDataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("device-event-contract.db").toAbsolutePath() + "?busy_timeout=10000");

        SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", rawDataSource);
        initializer.initSchemaIfEmpty();

        jdbc = new JdbcTemplate(rawDataSource);
        store = new DeviceEventStore(jdbc);
    }

    @Test
    void sqliteUsesExistingTimeDeviceAndChannelIndexesForTheActualAuthorizedStatement() {
        List<String> plan = new ArrayList<>();
        DeviceEventStore reader = new DeviceEventStore(new JdbcTemplate(rawDataSource) {
            @Override
            public <T> T query(String sql, ResultSetExtractor<T> extractor, Object... args) {
                plan.clear();
                plan.addAll(jdbc.query("EXPLAIN QUERY PLAN " + sql,
                    (rs, rowNum) -> rs.getString("detail"), args));
                return super.query(sql, extractor, args);
            }
        });
        var scope = new AuthorizedScope(ScopeMode.ALL_IN_SITE, SITE_A, Set.of(), Set.of(), Set.of(), Set.of());
        for (String index : List.of("ix_ev_time", "ix_ev_device", "ix_ev_channel")) {
            var device = "ix_ev_time".equals(index) ? null : "device-1";
            var channel = "ix_ev_channel".equals(index) ? "channel-1" : null;
            var query = new EventPageQuery(SITE_A, scope, device, channel, null, null, null, null, T0, T2, 1, 20);
            assertEquals(0L, reader.queryAuthorizedPage(query).total());
            assertTrue(plan.stream().anyMatch(line -> line.contains(index)), () -> "expected " + index + " in " + plan);
        }
    }

    @Test
    void pageAndCountShareTheStatementWhenAnotherConnectionInsertsAfterTheFirstRead() {
        String source = hex32("44");
        store.executeInWriteTransaction(() -> {
            store.insertSource(gbSource(source, SITE_A, "dev-1", null, hex32("11"), null, hex64("fa")));
            store.insertEvent(gbEvent(hex32("22"), source, SITE_A, "dev-1", null, T0, T0));
            return null;
        });
        AtomicInteger reads = new AtomicInteger();
        DeviceEventStore reader = new DeviceEventStore(new JdbcTemplate(rawDataSource) {
            @Override
            public <R> R query(PreparedStatementCreator creator, PreparedStatementSetter setter,
                                ResultSetExtractor<R> extractor) {
                R rows = super.query(creator, setter, extractor);
                if (reads.incrementAndGet() == 1) {
                    store.executeInWriteTransaction(() -> {
                        store.insertEvent(gbEvent(hex32("33"), source, SITE_A, "dev-1", null, T1, T1));
                        return null;
                    });
                }
                return rows;
            }
        });

        AuthorizedScope all = new AuthorizedScope(ScopeMode.ALL_IN_SITE, SITE_A, Set.of(), Set.of(), Set.of(), Set.of());
        EventPageSlice page = reader.queryAuthorizedPage(pageQuery(SITE_A, all, null, null, 1, 20));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event", Integer.class));
        assertEquals(1L, page.total());
        assertEquals(page.total(), page.items().size(), "another commit cannot split count and page");
        assertEquals(1, reads.get());
        assertEquals(hex32("22"), page.items().get(0).eventId());
        EventPageSlice pastEnd = reader.queryAuthorizedPage(pageQuery(SITE_A, all, null, null, 3, 1));
        assertEquals(2L, pastEnd.total());
        assertTrue(pastEnd.items().isEmpty());
        assertEquals(2, reads.get());
    }

    @Test
    @DisplayName("D01 — 验证三表 22/28/18=68 列、3 PK、5 UNIQUE、3 FK、4 STORED 生成列、12 CHECK、7 索引及三库 DDL 字节一致")
    void d01VerifiesExact68ColumnsConstraintsIndexesAndTriDialectParity() throws Exception {
        // 1. Exact column counts via pragma_table_xinfo (must include STORED generated columns!).
        int sourceCols = jdbc.queryForObject("SELECT COUNT(*) FROM pragma_table_xinfo('tb_event_source_state')", Integer.class);
        int eventCols = jdbc.queryForObject("SELECT COUNT(*) FROM pragma_table_xinfo('tb_event')", Integer.class);
        int signalCols = jdbc.queryForObject("SELECT COUNT(*) FROM pragma_table_xinfo('tb_event_signal')", Integer.class);
        assertEquals(22, sourceCols);
        assertEquals(28, eventCols);
        assertEquals(18, signalCols);
        assertEquals(68, sourceCols + eventCols + signalCols);

        // 2. Exact 4 STORED generated columns (hidden = 3 in SQLite pragma_table_xinfo).
        List<String> sourceGen = jdbc.queryForList(
            "SELECT name FROM pragma_table_xinfo('tb_event_source_state') WHERE hidden = 3 ORDER BY name", String.class);
        List<String> eventGen = jdbc.queryForList(
            "SELECT name FROM pragma_table_xinfo('tb_event') WHERE hidden = 3 ORDER BY name", String.class);
        List<String> signalGen = jdbc.queryForList(
            "SELECT name FROM pragma_table_xinfo('tb_event_signal') WHERE hidden = 3 ORDER BY name", String.class);
        assertEquals(List.of("channel_ref"), sourceGen);
        assertEquals(List.of("active_slot", "channel_ref", "search_at"), eventGen);
        assertEquals(List.of(), signalGen);

        // 3. Exact 3 primary keys.
        assertEquals(List.of("source_id"), jdbc.queryForList(
            "SELECT name FROM pragma_table_xinfo('tb_event_source_state') WHERE pk > 0", String.class));
        assertEquals(List.of("event_id"), jdbc.queryForList(
            "SELECT name FROM pragma_table_xinfo('tb_event') WHERE pk > 0", String.class));
        assertEquals(List.of("signal_id"), jdbc.queryForList(
            "SELECT name FROM pragma_table_xinfo('tb_event_signal') WHERE pk > 0", String.class));

        // 4. Exact 5 unique constraints (origin = 'u' in pragma_index_list).
        int sourceUnique = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pragma_index_list('tb_event_source_state') WHERE origin = 'u'", Integer.class);
        int eventUnique = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pragma_index_list('tb_event') WHERE origin = 'u'", Integer.class);
        int signalUnique = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pragma_index_list('tb_event_signal') WHERE origin = 'u'", Integer.class);
        assertEquals(2, sourceUnique);
        assertEquals(2, eventUnique);
        assertEquals(1, signalUnique);
        assertEquals(5, sourceUnique + eventUnique + signalUnique);

        // 5. Exact 3 foreign keys (distinct fk id count via pragma_foreign_key_list).
        int sourceFks = jdbc.queryForObject(
            "SELECT COUNT(DISTINCT id) FROM pragma_foreign_key_list('tb_event_source_state')", Integer.class);
        int eventFks = jdbc.queryForObject(
            "SELECT COUNT(DISTINCT id) FROM pragma_foreign_key_list('tb_event')", Integer.class);
        int signalFks = jdbc.queryForObject(
            "SELECT COUNT(DISTINCT id) FROM pragma_foreign_key_list('tb_event_signal')", Integer.class);
        assertEquals(0, sourceFks);
        assertEquals(1, eventFks);
        assertEquals(2, signalFks);
        assertEquals(3, sourceFks + eventFks + signalFks);

        // 6. Exact 12 named CHECK constraints across the 3 table DDLs.
        String allDdls = String.join("\n", jdbc.queryForList(
            "SELECT sql FROM sqlite_master WHERE type='table' AND name IN ('tb_event_source_state','tb_event','tb_event_signal')",
            String.class));
        for (String ck : List.of(
            "CONSTRAINT ck_es_type CHECK", "CONSTRAINT ck_es_channel CHECK", "CONSTRAINT ck_es_seq CHECK",
            "CONSTRAINT ck_es_gap CHECK", "CONSTRAINT ck_es_state CHECK",
            "CONSTRAINT ck_ev_type CHECK", "CONSTRAINT ck_ev_seq CHECK", "CONSTRAINT ck_ev_mode CHECK",
            "CONSTRAINT ck_ev_end CHECK",
            "CONSTRAINT ck_sg_outcome CHECK", "CONSTRAINT ck_sg_seq CHECK", "CONSTRAINT ck_sg_detail CHECK")) {
            assertTrue(allDdls.contains(ck), "Missing CHECK constraint: " + ck);
        }

        // 7. Exact 7 explicit secondary indexes.
        Set<String> indexes = new LinkedHashSet<>(jdbc.queryForList("""
            SELECT name FROM sqlite_master
            WHERE type='index' AND sql IS NOT NULL
              AND tbl_name IN ('tb_event_source_state','tb_event','tb_event_signal')
            ORDER BY name
            """, String.class));
        assertEquals(Set.of(
            "ix_es_asset", "ix_ev_time", "ix_ev_device", "ix_ev_channel",
            "ix_ev_resume", "ix_sg_event", "ix_sg_retention"), indexes);

        // 8. Verify exact DDL body parity with authoritative contract files for all 3 dialects.
        Path repoRoot = Path.of("").toAbsolutePath().getParent();
        for (String dialect : List.of("sqlite", "mysql", "postgresql")) {
            String contractSql = Files.readString(repoRoot.resolve("docs/contracts/device-event/v1/" + dialect + ".sql"));
            String migrationSql = Files.readString(repoRoot.resolve("sql/migration/" + dialect + "/1.0.49-device-events.sql"));
            String contractBody = contractSql.substring(contractSql.indexOf("CREATE TABLE tb_event_source_state"));
            String migrationBody = migrationSql.substring(migrationSql.indexOf("CREATE TABLE tb_event_source_state"));
            assertEquals(contractBody, migrationBody, "Migration DDL drifted from contract for dialect " + dialect);
        }
    }

    @Test
    @DisplayName("SQLite 事务外开启 PRAGMA foreign_keys = ON 并回读 = 1；运行时强制拦截 fk_ev_source / fk_sg_source / fk_sg_event")
    void sqliteEnforcesForeignKeysAtRuntimeOutsideTransactionsAndUsesBeginImmediate() {
        // Confirm default raw connection has PRAGMA foreign_keys = 0.
        assertEquals(0, jdbc.queryForObject("PRAGMA foreign_keys", Integer.class));

        // Inside executeInWriteTransaction: PRAGMA foreign_keys == 1, IMMEDIATE mode active, afterCommit fires.
        AtomicInteger afterCommitCalls = new AtomicInteger();
        store.executeInWriteTransaction(() -> {
            Connection con = DataSourceUtils.getConnection(rawDataSource);
            try {
                assertTrue(SqliteForeignKeys.isEnabled(con), "PRAGMA foreign_keys must read back as 1");
                assertFalse(con.getAutoCommit(), "Write transaction must be active");
                SQLiteConnection sqliteConn = con.unwrap(SQLiteConnection.class);
                assertEquals(SQLiteConfig.TransactionMode.IMMEDIATE, sqliteConn.getCurrentTransactionMode(),
                    "SQLite write transaction must use BEGIN IMMEDIATE");
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                DataSourceUtils.releaseConnection(con, rawDataSource);
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    afterCommitCalls.incrementAndGet();
                }
            });
            return null;
        });
        assertEquals(1, afterCommitCalls.get());

        // Rollback must NOT fire afterCommit.
        AtomicInteger rollbackAfterCommit = new AtomicInteger();
        assertThrows(RuntimeException.class, () -> store.executeInWriteTransaction(() -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    rollbackAfterCommit.incrementAndGet();
                }
            });
            throw new IllegalStateException("force rollback");
        }));
        assertEquals(0, rollbackAfterCommit.get());

        // Seed two distinct sources (src1, src2) and one event on src1.
        String src1 = hex32("a1");
        String src2 = hex32("a2");
        String ev1 = hex32("e1");
        store.executeInWriteTransaction(() -> {
            store.insertSource(gbSource(src1, SITE_A, "dev-01", "ch-01", hex32("r1"), hex32("c1"), hex64("f1")));
            store.insertSource(gbSource(src2, SITE_A, "dev-02", "ch-02", hex32("r2"), hex32("c2"), hex64("f2")));
            store.insertEvent(gbEvent(ev1, src1, SITE_A, "dev-01", "ch-01", T0, T0));
            return null;
        });

        // 1. fk_ev_source: event pointing to non-existent source MUST fail at runtime.
        assertThrows(DataAccessException.class, () -> store.executeInWriteTransaction(() ->
            store.insertEvent(gbEvent(hex32("e9"), hex32("99"), SITE_A, "dev-01", "ch-01", T0, T0))));

        // 2. fk_ev_source composite binding: event with mismatched deviceId/channelId for existing src1 MUST fail.
        assertThrows(DataAccessException.class, () -> store.executeInWriteTransaction(() ->
            store.insertEvent(gbEvent(hex32("e8"), src1, SITE_A, "dev-WRONG", "ch-01", T0, T0))));

        // 3. fk_sg_source: signal pointing to non-existent source MUST fail at runtime.
        assertThrows(DataAccessException.class, () -> store.executeInWriteTransaction(() ->
            store.insertSignal(gbTriggerSignal(hex32("s9"), hex32("99"), hex64("d9"), ev1, T0))));

        // 4. fk_sg_event: signal on src2 pointing to src1's event (cross-source reference) MUST fail at runtime.
        assertThrows(DataAccessException.class, () -> store.executeInWriteTransaction(() ->
            store.insertSignal(gbTriggerSignal(hex32("s8"), src2, hex64("d8"), ev1, T0))));

        // 5. Direct single-statement write outside executeInWriteTransaction also enforces PRAGMA foreign_keys = ON.
        assertThrows(DataAccessException.class, () ->
            store.insertSignal(gbTriggerSignal(hex32("s7"), hex32("99"), hex64("d7"), null, T0)));

        // 6. Fail-closed when an external transaction opened on raw SQLite without foreign_keys=on tries to write.
        TransactionTemplate unsafeOuterTx = new TransactionTemplate(new DataSourceTransactionManager(rawDataSource));
        IllegalStateException failClosed = assertThrows(IllegalStateException.class, () ->
            unsafeOuterTx.executeWithoutResult(status ->
                store.insertSource(gbSource(hex32("a3"), SITE_A, "dev-03", null, hex32("r3"), null, hex64("f3")))));
        assertTrue(failClosed.getMessage().contains("foreign_keys"), failClosed::getMessage);
    }

    @Test
    @DisplayName("CHECK 约束与唯一槽负向校验：非法策略组合、非法版本、回拨清理时间、残余明细及双 ACTIVE")
    void negativeCheckAndUniqueConstraintsAreEnforcedByDatabase() {
        String srcGb = hex32("b1");
        String srcOnvif = hex32("b2");

        // GB28181 + on1-seq must be rejected (ck_es_state).
        assertThrows(DataAccessException.class, () -> store.insertSource(new EventSourceStateRow(
            srcGb, SITE_A, "GB28181", "motion.detected", "dev-01", null, null,
            hex32("r1"), null, hex64("f1"), "src1-gb", "on1-seq", "PULSE",
            null, 1L, null, null, null, null, null, 1L, T0)));

        // ONVIF + gb1 must be rejected (ck_es_state).
        assertThrows(DataAccessException.class, () -> store.insertSource(new EventSourceStateRow(
            srcOnvif, SITE_A, "ONVIF", "motion.detected", "dev-02", null, null,
            hex32("r2"), null, hex64("f2"), "src1-onvif", "gb1", "LIVE",
            0, 1L, null, null, null, null, null, 1L, T0)));

        // Insert valid GB and ONVIF sources.
        store.insertSource(gbSource(srcGb, SITE_A, "dev-01", null, hex32("r1"), null, hex64("f1")));
        store.insertSource(onvifSource(srcOnvif, SITE_A, "dev-02", null, hex32("r2"), null, hex64("f2")));

        // ONVIF ENDED event with revision = 1 (< 2) must be rejected (ck_ev_mode).
        assertThrows(DataAccessException.class, () -> store.insertEvent(new EventRow(
            hex32("e1"), srcOnvif, SITE_A, "ONVIF", "motion.detected", "dev-02", null, null,
            "Cam", null, hex64("k1"), ONVIF_ORIGINAL, "DURATION", "ENDED", 1L, null,
            T0, T0, T1, T1, T1, null, null, null, null, "1", "scope-1", T1)));

        // Insert first valid ACTIVE ONVIF event -> active_slot generated as 1.
        String activeEv1 = hex32("e2");
        store.insertEvent(onvifActiveEvent(activeEv1, srcOnvif, SITE_A, "dev-02", null, T0, "1", "scope-1"));
        EventRow loaded = store.findEventById(activeEv1).orElseThrow();
        assertEquals(1, loaded.activeSlot());
        assertEquals("", loaded.channelRef());
        assertEquals(T0, loaded.searchAt());

        // Second simultaneous ACTIVE ONVIF event on same source must be rejected (uq_ev_active).
        assertThrows(DataAccessException.class, () -> store.insertEvent(
            onvifActiveEvent(hex32("e3"), srcOnvif, SITE_A, "dev-02", null, T1, "2", "scope-1")));

        // These rows are identical to legal inputs except for the boolean or event revision being tested.
        var sourceBefore = jdbc.queryForList("SELECT * FROM tb_event_source_state ORDER BY source_id");
        var eventBefore = jdbc.queryForList("SELECT * FROM tb_event ORDER BY event_id");
        var signalsBefore = jdbc.queryForList("SELECT * FROM tb_event_signal ORDER BY signal_id");
        for (EventSignalRow invalid : List.of(
                new EventSignalRow(hex32("b1"), srcOnvif, hex64("d5"), T1, "BASELINE", null, null,
                    null, "SNAPSHOT", 2, ONVIF_ORIGINAL, T1, "1", null, null, "2", "scope-1", null),
                new EventSignalRow(hex32("b2"), srcOnvif, hex64("d6"), T1, "CREATED", activeEv1, 2L,
                    null, "ACTIVE", 1, ONVIF_ORIGINAL, T1, "1", null, null, "2", "scope-1", null),
                new EventSignalRow(hex32("b3"), srcOnvif, hex64("d7"), T1, "UPDATED", activeEv1, 1L,
                    null, "ACTIVE", 1, ONVIF_ORIGINAL, T1, "1", null, null, "2", "scope-1", null))) {
            var error = assertThrows(DataAccessException.class, () -> store.insertSignal(invalid));
            assertTrue(error.getMostSpecificCause().getMessage().contains(
                "BASELINE".equals(invalid.outcome()) ? "ck_sg_detail" : "ck_sg_outcome"));
            assertEquals(sourceBefore, jdbc.queryForList("SELECT * FROM tb_event_source_state ORDER BY source_id"));
            assertEquals(eventBefore, jdbc.queryForList("SELECT * FROM tb_event ORDER BY event_id"));
            assertEquals(signalsBefore, jdbc.queryForList("SELECT * FROM tb_event_signal ORDER BY signal_id"));
        }

        // Signal with detail_cleared_at < received_at must be rejected (ck_sg_detail).
        String gbEv = hex32("e4");
        store.insertEvent(gbEvent(gbEv, srcGb, SITE_A, "dev-01", null, T1, T1));
        assertThrows(DataAccessException.class, () -> store.insertSignal(new EventSignalRow(
            hex32("s1"), srcGb, hex64("d1"), T1, "CREATED", gbEv, 1L,
            T0, // detail_cleared_at < received_at!
            null, null, null, null, null, null, null, null, null, null)));

        // Signal with detail_cleared_at != null AND remaining non-null detail column must be rejected (ck_sg_detail).
        assertThrows(DataAccessException.class, () -> store.insertSignal(new EventSignalRow(
            hex32("s2"), srcGb, hex64("d2"), T0, "CREATED", gbEv, 1L,
            T1,
            null, null, null, null, null, null, null, null, null, "attr1-leftover")));
    }

    @Test
    @DisplayName("来源/事件条件更新与 FOR UPDATE 查询在版本匹配时成功、版本过期时返回 0")
    void conditionalUpdatesRespectVersionAndStatusGuards() {
        String srcId = hex32("c1");
        String fp = hex64("fp1");
        String evId = hex32("ev1");
        String corrKey = hex64("corr1");

        store.executeInWriteTransaction(() -> {
            assertEquals(1, store.insertSource(onvifSource(srcId, SITE_A, "dev-1", "ch-1", hex32("r1"), hex32("cr1"), fp)));
            EventSourceStateRow src = store.findSourceByFingerprintForUpdate(SITE_A, fp).orElseThrow();
            assertEquals("ch-1", src.channelRef());
            assertEquals(1L, src.stateVersion());

            EventSourceStateRow nextSrc = new EventSourceStateRow(
                src.sourceId(), src.siteId(), src.protocol(), src.eventType(), src.deviceId(), src.channelId(),
                null, src.registrationId(), src.channelRegistrationId(), src.sourceFingerprint(), src.sourceIdentity(),
                src.dedupStrategy(), "LIVE", 1, 1L, "10", "scope-a", T1, null, null, 2L, T1);
            assertEquals(0, store.updateSourceConditional(srcId, 99L, 1L, "LIVE", nextSrc));
            assertEquals(1, store.updateSourceConditional(srcId, 1L, 1L, "LIVE", nextSrc));
            assertEquals(2L, store.findSourceByIdForUpdate(srcId).orElseThrow().stateVersion());

            EventRow active = new EventRow(
                evId, srcId, SITE_A, "ONVIF", "motion.detected", "dev-1", "ch-1", null,
                "Gate", "Main", hex64("sk1"), ONVIF_ORIGINAL, "DURATION", "ACTIVE", 1L, null,
                T0, T0, T0, T0, null, null, null, null, corrKey, "10", "scope-a", T0);
            assertEquals(1, store.insertEvent(active));
            assertEquals(evId, store.findActiveEventBySourceForUpdate(srcId).orElseThrow().eventId());
            assertEquals(1, store.findEventsByCorrelationKeyForUpdate(srcId, corrKey).size());

            EventRow ended = new EventRow(
                evId, srcId, SITE_A, "ONVIF", "motion.detected", "dev-1", "ch-1", null,
                "Gate", "Main", hex64("sk1"), ONVIF_ORIGINAL, "DURATION", "ENDED", 2L, null,
                T0, T0, T2, T2, T2, null, null, null, corrKey, "11", "scope-a", T2);
            assertEquals(0, store.updateEventConditional(srcId, evId, "UNKNOWN", 1L, ended));
            assertEquals(0, store.updateEventConditional(srcId, evId, "ACTIVE", 2L, ended));
            assertEquals(1, store.updateEventConditional(srcId, evId, "ACTIVE", 1L, ended));

            EventRow reloaded = store.findEventByIdForUpdate(evId).orElseThrow();
            assertEquals("ENDED", reloaded.status());
            assertEquals(2L, reloaded.revision());
            assertNull(reloaded.activeSlot(), "ENDED event must clear active_slot to NULL");
            assertTrue(store.findActiveEventBySourceForUpdate(srcId).isEmpty());

            EventSignalRow sig = new EventSignalRow(
                hex32("sg1"), srcId, hex64("dk1"), T2, "UPDATED", evId, 2L,
                null, "INACTIVE", 0, ONVIF_ORIGINAL, T2, "sub-1", "notif-1", "ev-src-1", "11", "scope-a", "attr1");
            assertEquals(1, store.insertSignal(sig));
            assertTrue(store.findSignalByDedupKey(srcId, hex64("dk1")).isPresent());
            return null;
        });
    }

    @Test
    @DisplayName("授权查询：DENIED/ALL_IN_SITE/SCOPED(配对ChannelScope)、[from,to)半开区间、同毫秒纳秒排序与超末页")
    void authorizedPageAndDetailQueriesRespectScopeBoundsNanosecondOrderingAndTotal() {
        String reg1 = hex32("11");
        String reg2 = hex32("22");
        String chReg1a = hex32("31");
        String chReg1b = hex32("32");

        String srcDevLevel = hex32("41"); // (reg1, null)
        String srcCh1a = hex32("42");     // (reg1, chReg1a)
        String srcCh1b = hex32("43");     // (reg1, chReg1b)
        String srcDev2 = hex32("44");     // (reg2, chReg1a) - SAME chReg1a under DIFFERENT reg2 to prove paired check!
        String srcSiteB = hex32("45");    // different site

        String nanoEarly = "2026-12-25T10:00:05.123000001Z";
        String nanoLate  = "2026-12-25T10:00:05.123999999Z";
        String nanoSameMsBoundary = "2026-12-25T10:00:06.000000000Z";

        // Deliberately give the earlier nanosecond event a LARGER eventId to prove search_at nanosecond wins over event_id!
        String evEarlyNanoBiggerId = "ffffffffffffffffffffffffffffffff";
        String evLateNanoSmallerId = "00000000000000000000000000000001";
        String evCh1b = "55555555555555555555555555555555";
        String evDev2 = "66666666666666666666666666666666";
        String evSiteB = "77777777777777777777777777777777";

        store.executeInWriteTransaction(() -> {
            store.insertSource(gbSource(srcDevLevel, SITE_A, "dev-1", null, reg1, null, hex64("fa")));
            store.insertSource(gbSource(srcCh1a, SITE_A, "dev-1", "ch-a", reg1, chReg1a, hex64("fb")));
            store.insertSource(gbSource(srcCh1b, SITE_A, "dev-1", "ch-b", reg1, chReg1b, hex64("fc")));
            store.insertSource(gbSource(srcDev2, SITE_A, "dev-2", "ch-a", reg2, chReg1a, hex64("fd")));
            store.insertSource(gbSource(srcSiteB, SITE_B, "dev-1", null, reg1, null, hex64("fe")));

            // Device-level event: occurred_at = null -> search_at falls back to received_at (nanoEarly).
            store.insertEvent(gbEvent(evEarlyNanoBiggerId, srcDevLevel, SITE_A, "dev-1", null, null, nanoEarly));
            // Channel 1a event: occurred_at = nanoLate (same millisecond .123, later nanosecond).
            store.insertEvent(gbEvent(evLateNanoSmallerId, srcCh1a, SITE_A, "dev-1", "ch-a", nanoLate, nanoSameMsBoundary));
            // Channel 1b event: search_at = nanoSameMsBoundary.
            store.insertEvent(gbEvent(evCh1b, srcCh1b, SITE_A, "dev-1", "ch-b", nanoSameMsBoundary, nanoSameMsBoundary));
            // Device 2 event: search_at = T1.
            store.insertEvent(gbEvent(evDev2, srcDev2, SITE_A, "dev-2", "ch-a", T1, T1));
            // Site B event: must never leak into Site A queries.
            store.insertEvent(gbEvent(evSiteB, srcSiteB, SITE_B, "dev-1", null, nanoSameMsBoundary, nanoSameMsBoundary));
            return null;
        });

        // 1. DENIED scope -> 0 rows, total 0, detail empty.
        AuthorizedScope denied = AuthorizedScope.denied(SITE_A);
        EventPageSlice deniedSlice = store.queryAuthorizedPage(pageQuery(SITE_A, denied, null, null, 1, 20));
        assertEquals(0L, deniedSlice.total());
        assertTrue(deniedSlice.items().isEmpty());
        assertTrue(store.findAuthorizedEventById(evEarlyNanoBiggerId, denied).isEmpty());

        // 2. ALL_IN_SITE -> 4 Site A events ordered by search_at DESC, event_id DESC (Site B excluded!).
        AuthorizedScope allSiteA = new AuthorizedScope(ScopeMode.ALL_IN_SITE, SITE_A, Set.of(), Set.of(), Set.of(), Set.of());
        EventPageSlice allSlice = store.queryAuthorizedPage(pageQuery(SITE_A, allSiteA, null, null, 1, 20));
        assertEquals(4L, allSlice.total());
        assertEquals(List.of(evCh1b, evLateNanoSmallerId, evEarlyNanoBiggerId, evDev2),
            allSlice.items().stream().map(EventRow::eventId).toList());
        assertTrue(store.findAuthorizedEventById(evSiteB, allSiteA).isEmpty());

        // 3. ALL_IN_SITE with deniedChannels = {(reg1, chReg1a)}:
        //    MUST exclude evLateNanoSmallerId, MUST KEEP device-level evEarlyNanoBiggerId (channel_registration_id IS NULL)
        //    and MUST KEEP (reg2, chReg1a) evDev2 because denied ChannelScope is paired!
        AuthorizedScope allMinusCh1a = new AuthorizedScope(
            ScopeMode.ALL_IN_SITE, SITE_A, Set.of(), Set.of(), Set.of(), Set.of(new ChannelScope(reg1, chReg1a)));
        EventPageSlice minusCh1aSlice = store.queryAuthorizedPage(pageQuery(SITE_A, allMinusCh1a, null, null, 1, 20));
        assertEquals(3L, minusCh1aSlice.total());
        assertEquals(List.of(evCh1b, evEarlyNanoBiggerId, evDev2),
            minusCh1aSlice.items().stream().map(EventRow::eventId).toList());
        assertTrue(store.findAuthorizedEventById(evLateNanoSmallerId, allMinusCh1a).isEmpty());
        assertTrue(store.findAuthorizedEventById(evEarlyNanoBiggerId, allMinusCh1a).isPresent());
        assertTrue(store.findAuthorizedEventById(evDev2, allMinusCh1a).isPresent());

        // 4. SCOPED with paired ChannelScope(reg1, chReg1a) ONLY:
        //    MUST see ONLY evLateNanoSmallerId; MUST NOT see device-level evEarlyNanoBiggerId (E13),
        //    evCh1b, or evDev2 (different registrationId even with same chReg1a).
        AuthorizedScope onlyCh1a = new AuthorizedScope(
            ScopeMode.SCOPED, SITE_A, Set.of(), Set.of(new ChannelScope(reg1, chReg1a)), Set.of(), Set.of());
        EventPageSlice onlyCh1aSlice = store.queryAuthorizedPage(pageQuery(SITE_A, onlyCh1a, null, null, 1, 20));
        assertEquals(1L, onlyCh1aSlice.total());
        assertEquals(List.of(evLateNanoSmallerId), onlyCh1aSlice.items().stream().map(EventRow::eventId).toList());
        assertTrue(store.findAuthorizedEventById(evLateNanoSmallerId, onlyCh1a).isPresent());
        assertTrue(store.findAuthorizedEventById(evEarlyNanoBiggerId, onlyCh1a).isEmpty());
        assertTrue(store.findAuthorizedEventById(evDev2, onlyCh1a).isEmpty());

        // 5. Half-open [from, to): [nanoEarly, nanoSameMsBoundary) includes nanoEarly & nanoLate, excludes nanoSameMsBoundary.
        EventPageSlice rangeSlice = store.queryAuthorizedPage(
            pageQuery(SITE_A, allSiteA, nanoEarly, nanoSameMsBoundary, 1, 20));
        assertEquals(2L, rangeSlice.total());
        assertEquals(List.of(evLateNanoSmallerId, evEarlyNanoBiggerId),
            rangeSlice.items().stream().map(EventRow::eventId).toList());

        // 6. Beyond last page: page 3 of size 2 when total = 4 -> empty items, accurate total = 4.
        EventPageSlice beyond = store.queryAuthorizedPage(pageQuery(SITE_A, allSiteA, null, null, 3, 2));
        assertEquals(4L, beyond.total());
        assertTrue(beyond.items().isEmpty());
    }

    @Test
    @DisplayName("P1 — SQLite commit()/rollback() 不在 afterCommit 期间重复持写锁，且清理后恢复原始 transactionMode")
    void sqliteCommitAndRollbackReleaseWriteLockBeforeAfterCommitAndRestoreTransactionMode() throws Exception {
        Path dbPath = tempDir.resolve("device-event-contract.db").toAbsolutePath();

        // (a) Inside afterCommit() of executeInWriteTransaction(), a second connection with busy_timeout=0
        //     MUST be able to immediately execute BEGIN IMMEDIATE + write + COMMIT without SQLITE_BUSY!
        AtomicInteger afterCommitRan = new AtomicInteger();
        String src1 = hex32("d1");
        String src2 = hex32("d2");
        store.executeInWriteTransaction(() -> {
            store.insertSource(gbSource(src1, SITE_A, "dev-after-1", null, hex32("r1"), null, hex64("fd1")));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    afterCommitRan.incrementAndGet();
                    try (Connection second = DriverManager.getConnection("jdbc:sqlite:" + dbPath + "?busy_timeout=0");
                         Statement stmt = second.createStatement()) {
                        stmt.execute("PRAGMA foreign_keys = ON");
                        stmt.execute("BEGIN IMMEDIATE");
                        try (var ps = second.prepareStatement("""
                            INSERT INTO tb_event_source_state (
                                source_id, site_id, protocol, event_type, device_id, channel_id,
                                registration_id, channel_registration_id, source_fingerprint, source_identity,
                                dedup_strategy, continuity, baseline_active, capture_epoch,
                                last_sequence, sequence_scope, last_order_at, gap_reason, gap_at,
                                state_version, updated_at
                            ) VALUES (?, ?, 'GB28181', 'motion.detected', 'dev-after-2', NULL,
                                ?, NULL, ?, 'src1-second', 'gb1', 'PULSE', NULL, 1,
                                NULL, NULL, NULL, NULL, NULL, 1, ?)
                            """)) {
                            ps.setString(1, src2);
                            ps.setString(2, SITE_A);
                            ps.setString(3, hex32("r2"));
                            ps.setString(4, hex64("fd2"));
                            ps.setString(5, T0);
                            assertEquals(1, ps.executeUpdate());
                        }
                        stmt.execute("COMMIT");
                    } catch (Exception e) {
                        throw new AssertionError(
                            "Second connection failed BEGIN IMMEDIATE during afterCommit (spurious write lock held!)", e);
                    }
                }
            });
            return null;
        });
        assertEquals(1, afterCommitRan.get());
        assertTrue(store.findSourceById(src1).isPresent());
        assertTrue(store.findSourceById(src2).isPresent());

        // (b) Verify connectionConfig.getTransactionMode() is restored after BOTH commit and rollback
        //     for BOTH DEFERRED and pre-set IMMEDIATE initial modes on a pooled/reused connection.
        for (SQLiteConfig.TransactionMode initialMode : List.of(
            SQLiteConfig.TransactionMode.DEFERRED, SQLiteConfig.TransactionMode.IMMEDIATE)) {
            try (Connection rawConn = DriverManager.getConnection("jdbc:sqlite:" + dbPath + "?busy_timeout=10000")) {
                SQLiteConnection sqliteConn = rawConn.unwrap(SQLiteConnection.class);
                sqliteConn.getConnectionConfig().setTransactionMode(initialMode);
                SingleConnectionDataSource singleDs = new SingleConnectionDataSource(rawConn, true);
                DeviceEventStore singleStore = new DeviceEventStore(new JdbcTemplate(singleDs));

                // Commit path: transaction runs in IMMEDIATE, config restored to initialMode after completion.
                String commitSrc = hex32(initialMode == SQLiteConfig.TransactionMode.DEFERRED ? "e1" : "e2");
                singleStore.executeInWriteTransaction(() -> {
                    assertEquals(SQLiteConfig.TransactionMode.IMMEDIATE, sqliteConn.getCurrentTransactionMode());
                    assertEquals(SQLiteConfig.TransactionMode.DEFERRED, sqliteConn.getConnectionConfig().getTransactionMode(),
                        "Config must be switched to DEFERRED after BEGIN IMMEDIATE so commit() does not re-acquire write lock");
                    singleStore.insertSource(gbSource(commitSrc, SITE_A, "dev-" + commitSrc, null,
                        hex32("r3"), null, hex64("f" + commitSrc)));
                    return null;
                });
                assertTrue(rawConn.getAutoCommit());
                assertEquals(initialMode, sqliteConn.getConnectionConfig().getTransactionMode(),
                    "Commit must restore initial transactionMode " + initialMode);

                // Rollback path: config also restored to initialMode after rollback.
                String rbSrc = hex32(initialMode == SQLiteConfig.TransactionMode.DEFERRED ? "e3" : "e4");
                assertThrows(IllegalStateException.class, () -> singleStore.executeInWriteTransaction(() -> {
                    assertEquals(SQLiteConfig.TransactionMode.IMMEDIATE, sqliteConn.getCurrentTransactionMode());
                    singleStore.insertSource(gbSource(rbSrc, SITE_A, "dev-" + rbSrc, null,
                        hex32("r4"), null, hex64("f" + rbSrc)));
                    throw new IllegalStateException("force rollback");
                }));
                assertTrue(rawConn.getAutoCommit());
                assertEquals(initialMode, sqliteConn.getConnectionConfig().getTransactionMode(),
                    "Rollback must restore initial transactionMode " + initialMode);
                assertTrue(singleStore.findSourceById(rbSrc).isEmpty());
            }
        }
    }

    @Test
    @DisplayName("P2 — 扩展授权查询：deniedRegistrations、组合 SCOPED、空 SCOPED、>200 分片行值 IN 及全部可选筛选")
    void authorizedPageCoversDeniedRegistrationsCombinedScopedChunkedChannelsAndAllOptionalFilters() {
        String reg1 = hex32("a1");
        String reg2 = hex32("a2");
        String chReg1a = hex32("c1");
        String chReg1b = hex32("c2");
        String chReg2a = hex32("c3");

        String srcGbDev1 = hex32("51");      // (reg1, null) GB28181
        String srcGbCh1a = hex32("52");      // (reg1, chReg1a) GB28181
        String srcOnvifCh1b = hex32("53");   // (reg1, chReg1b) ONVIF
        String srcOnvifCh2a = hex32("54");   // (reg2, chReg2a) ONVIF

        String evGbDev1 = hex32("61");
        String evGbCh1a = hex32("62");
        String evOnvifActive = hex32("63");
        String evOnvifEnded = hex32("64");

        store.executeInWriteTransaction(() -> {
            store.insertSource(gbSource(srcGbDev1, SITE_A, "dev-1", null, reg1, null, hex64("11")));
            store.insertSource(gbSource(srcGbCh1a, SITE_A, "dev-1", "ch-a", reg1, chReg1a, hex64("12")));
            store.insertSource(onvifSource(srcOnvifCh1b, SITE_A, "dev-1", "ch-b", reg1, chReg1b, hex64("13")));
            store.insertSource(onvifSource(srcOnvifCh2a, SITE_A, "dev-2", "ch-a", reg2, chReg2a, hex64("14")));

            store.insertEvent(gbEvent(evGbDev1, srcGbDev1, SITE_A, "dev-1", null, T0, T0));
            store.insertEvent(gbEvent(evGbCh1a, srcGbCh1a, SITE_A, "dev-1", "ch-a", T1, T1));
            store.insertEvent(onvifActiveEvent(evOnvifActive, srcOnvifCh1b, SITE_A, "dev-1", "ch-b", T2, "1", "s1"));
            store.insertEvent(new EventRow(
                evOnvifEnded, srcOnvifCh2a, SITE_A, "ONVIF", "motion.detected", "dev-2", "ch-a", null,
                "Cam-2", "Ch-a", hex64("sk2"), ONVIF_ORIGINAL, "DURATION", "ENDED", 2L, null,
                T0, T0, T2, T2, T2, null, null, null, null, "2", "s2", T2));
            return null;
        });

        // 1. ALL_IN_SITE + deniedRegistrations={reg1} -> excludes all 3 reg1 events, leaves only reg2 event.
        AuthorizedScope denyReg1 = new AuthorizedScope(
            ScopeMode.ALL_IN_SITE, SITE_A, Set.of(), Set.of(), Set.of(reg1), Set.of());
        EventPageSlice denyReg1Slice = store.queryAuthorizedPage(pageQuery(SITE_A, denyReg1, null, null, 1, 20));
        assertEquals(1L, denyReg1Slice.total());
        assertEquals(List.of(evOnvifEnded), denyReg1Slice.items().stream().map(EventRow::eventId).toList());

        // 2. SCOPED combining allowedRegistrations={reg1} + allowedChannels={(reg2, chReg2a)} + deniedChannels={(reg1, chReg1a)}:
        //    sees evGbDev1 (reg1, null), evOnvifActive (reg1, chReg1b), evOnvifEnded (reg2, chReg2a); excludes evGbCh1a!
        AuthorizedScope combined = new AuthorizedScope(
            ScopeMode.SCOPED, SITE_A,
            Set.of(reg1),
            Set.of(new ChannelScope(reg2, chReg2a)),
            Set.of(),
            Set.of(new ChannelScope(reg1, chReg1a)));
        EventPageSlice combinedSlice = store.queryAuthorizedPage(pageQuery(SITE_A, combined, null, null, 1, 20));
        assertEquals(3L, combinedSlice.total());
        assertEquals(Set.of(evGbDev1, evOnvifActive, evOnvifEnded),
            new HashSet<>(combinedSlice.items().stream().map(EventRow::eventId).toList()));

        // 3. Empty SCOPED (no allowedRegistrations and no allowedChannels) -> 0 items, total 0.
        AuthorizedScope emptyScoped = new AuthorizedScope(
            ScopeMode.SCOPED, SITE_A, Set.of(), Set.of(), Set.of(), Set.of());
        EventPageSlice emptySlice = store.queryAuthorizedPage(pageQuery(SITE_A, emptyScoped, null, null, 1, 20));
        assertEquals(0L, emptySlice.total());
        assertTrue(emptySlice.items().isEmpty());

        // 4. Chunked row-value IN (> 200 pairs = 250 pairs in both allowedChannels and deniedChannels).
        Set<ChannelScope> manyAllowed = new HashSet<>();
        Set<ChannelScope> manyDenied = new HashSet<>();
        for (int i = 0; i < 249; i++) {
            String suffix = String.format("%04x", i);
            manyAllowed.add(new ChannelScope(hex32("aa" + suffix), hex32("bb" + suffix)));
            manyDenied.add(new ChannelScope(hex32("cc" + suffix), hex32("dd" + suffix)));
        }
        manyAllowed.add(new ChannelScope(reg1, chReg1a));
        manyAllowed.add(new ChannelScope(reg1, chReg1b));
        manyDenied.add(new ChannelScope(reg1, chReg1a));
        AuthorizedScope largeChunked = new AuthorizedScope(
            ScopeMode.SCOPED, SITE_A, Set.of(), manyAllowed, Set.of(), manyDenied);
        EventPageSlice chunkedSlice = store.queryAuthorizedPage(pageQuery(SITE_A, largeChunked, null, null, 1, 20));
        assertEquals(1L, chunkedSlice.total());
        assertEquals(List.of(evOnvifActive), chunkedSlice.items().stream().map(EventRow::eventId).toList());

        // 5. All optional filters: deviceId, channelId, protocol, eventType, eventMode, status.
        AuthorizedScope allSiteA = new AuthorizedScope(
            ScopeMode.ALL_IN_SITE, SITE_A, Set.of(), Set.of(), Set.of(), Set.of());
        assertEquals(3L, store.queryAuthorizedPage(new EventPageQuery(
            SITE_A, allSiteA, "dev-1", null, null, null, null, null, null, null, 1, 20)).total());
        assertEquals(List.of(evOnvifActive), store.queryAuthorizedPage(new EventPageQuery(
            SITE_A, allSiteA, "dev-1", "ch-b", null, null, null, null, null, null, 1, 20))
            .items().stream().map(EventRow::eventId).toList());
        assertEquals(2L, store.queryAuthorizedPage(new EventPageQuery(
            SITE_A, allSiteA, null, null, "ONVIF", null, null, null, null, null, 1, 20)).total());
        assertEquals(4L, store.queryAuthorizedPage(new EventPageQuery(
            SITE_A, allSiteA, null, null, null, "motion.detected", null, null, null, null, 1, 20)).total());
        assertEquals(2L, store.queryAuthorizedPage(new EventPageQuery(
            SITE_A, allSiteA, null, null, null, null, "INSTANT", null, null, null, 1, 20)).total());
        assertEquals(List.of(evOnvifEnded), store.queryAuthorizedPage(new EventPageQuery(
            SITE_A, allSiteA, "dev-2", "ch-a", "ONVIF", "motion.detected", "DURATION", "ENDED", null, null, 1, 20))
            .items().stream().map(EventRow::eventId).toList());
    }

    @Test
    @DisplayName("P2 — executeInNewWriteTransaction (REQUIRES_NEW) 正确挂起并恢复外层事务连接")
    void executeInNewWriteTransactionSuspendsAndResumesOuterTransactionCleanly() {
        // Enable WAL so an outer DEFERRED read transaction and an inner BEGIN IMMEDIATE write transaction coexist cleanly.
        jdbc.execute("PRAGMA journal_mode=WAL");
        DriverManagerDataSource fkDs = new DriverManagerDataSource();
        fkDs.setDriverClassName("org.sqlite.JDBC");
        fkDs.setUrl("jdbc:sqlite:" + tempDir.resolve("device-event-contract.db").toAbsolutePath()
            + "?busy_timeout=10000&foreign_keys=on");
        DeviceEventStore fkStore = new DeviceEventStore(new JdbcTemplate(fkDs));
        TransactionTemplate outerTx = new TransactionTemplate(new DataSourceTransactionManager(fkDs));

        String innerSrc = hex32("91");
        AtomicReference<Connection> outerBefore = new AtomicReference<>();
        AtomicReference<Connection> innerConn = new AtomicReference<>();
        AtomicReference<Connection> outerAfter = new AtomicReference<>();

        assertThrows(IllegalStateException.class, () -> outerTx.executeWithoutResult(status -> {
            Connection before = DataSourceUtils.getConnection(fkDs);
            outerBefore.set(before);
            DataSourceUtils.releaseConnection(before, fkDs);

            fkStore.executeInNewWriteTransaction(() -> {
                Connection inner = DataSourceUtils.getConnection(fkDs);
                innerConn.set(inner);
                DataSourceUtils.releaseConnection(inner, fkDs);
                assertTrue(inner != before, "REQUIRES_NEW must use an independent connection");
                fkStore.insertSource(gbSource(innerSrc, SITE_A, "dev-new-tx", null, hex32("r9"), null, hex64("f9")));
                return null;
            });

            Connection after = DataSourceUtils.getConnection(fkDs);
            outerAfter.set(after);
            DataSourceUtils.releaseConnection(after, fkDs);
            throw new IllegalStateException("roll back outer tx only");
        }));

        assertSame(outerBefore.get(), outerAfter.get(), "Outer connection must be cleanly resumed after REQUIRES_NEW");
        assertTrue(fkStore.findSourceById(innerSrc).isPresent(),
            "REQUIRES_NEW transaction must remain committed even when outer transaction rolls back");
    }

    @Test
    @DisplayName("P2 — MySQL 与 PostgreSQL 方言在 *ForUpdate 查询上附加 FOR UPDATE 行锁子句")
    void nonSqliteDialectsAppendForUpdateClauseOnLockingLookups() throws Exception {
        for (Object[] spec : new Object[][] {
            {"PostgreSQL", "jdbc:postgresql://localhost:5432/voglander", DbType.POSTGRE_SQL},
            {"MySQL", "jdbc:mysql://localhost:3306/voglander", DbType.MYSQL}
        }) {
            String product = (String) spec[0];
            String url = (String) spec[1];
            DbType expectedDialect = (DbType) spec[2];

            DataSource mockDs = mock(DataSource.class);
            Connection mockConn = mock(Connection.class);
            DatabaseMetaData mockMeta = mock(DatabaseMetaData.class);
            when(mockDs.getConnection()).thenReturn(mockConn);
            when(mockConn.getMetaData()).thenReturn(mockMeta);
            when(mockMeta.getDatabaseProductName()).thenReturn(product);
            when(mockMeta.getURL()).thenReturn(url);

            List<String> capturedSql = new ArrayList<>();
            JdbcTemplate spyJdbc = mock(JdbcTemplate.class);
            when(spyJdbc.getDataSource()).thenReturn(mockDs);
            when(spyJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
                capturedSql.add(inv.getArgument(0));
                return List.of();
            });

            DeviceEventStore dialectStore = new DeviceEventStore(spyJdbc);
            assertEquals(expectedDialect, dialectStore.dialect());

            dialectStore.findSourceByFingerprintForUpdate(SITE_A, hex64("fp"));
            dialectStore.findSourceByIdForUpdate(hex32("s1"));
            dialectStore.findEventByIdForUpdate(hex32("e1"));
            dialectStore.findActiveEventBySourceForUpdate(hex32("s1"));
            dialectStore.findEventsByCorrelationKeyForUpdate(hex32("s1"), hex64("ck"));

            assertEquals(5, capturedSql.size());
            for (String sql : capturedSql) {
                assertTrue(sql.endsWith(" FOR UPDATE"), () -> product + " query must end with FOR UPDATE: " + sql);
            }
        }
    }

    private static EventPageQuery pageQuery(String siteId, AuthorizedScope scope, String fromUtc30, String toUtc30,
                                            int page, int size) {
        return new EventPageQuery(siteId, scope, null, null, null, null, null, null, fromUtc30, toUtc30, page, size);
    }

    private static EventSourceStateRow gbSource(String sourceId, String siteId, String deviceId, String channelId,
                                                String regId, String chRegId, String fp) {
        return new EventSourceStateRow(
            sourceId, siteId, "GB28181", "motion.detected", deviceId, channelId, null,
            regId, chRegId, fp, "src1-" + sourceId, "gb1", "PULSE",
            null, 1L, null, null, null, null, null, 1L, T0);
    }

    private static EventSourceStateRow onvifSource(String sourceId, String siteId, String deviceId, String channelId,
                                                   String regId, String chRegId, String fp) {
        return new EventSourceStateRow(
            sourceId, siteId, "ONVIF", "motion.detected", deviceId, channelId, null,
            regId, chRegId, fp, "src1-" + sourceId, "on1-seq", "LIVE",
            0, 1L, null, null, null, null, null, 1L, T0);
    }

    private static EventRow gbEvent(String eventId, String sourceId, String siteId, String deviceId, String channelId,
                                    String occurredAt, String receivedAt) {
        return new EventRow(
            eventId, sourceId, siteId, "GB28181", "motion.detected", deviceId, channelId, null,
            "Cam-" + deviceId, channelId == null ? null : "Ch-" + channelId,
            null, GB_ORIGINAL, "INSTANT", "OCCURRED", 1L, null,
            occurredAt, receivedAt, receivedAt, null, null, null,
            null, "1", null, null, null, null);
    }

    private static EventRow onvifActiveEvent(String eventId, String sourceId, String siteId, String deviceId,
                                             String channelId, String occurredAt, String seq, String scope) {
        return new EventRow(
            eventId, sourceId, siteId, "ONVIF", "motion.detected", deviceId, channelId, null,
            "Cam-" + deviceId, channelId == null ? null : "Ch-" + channelId,
            hex64("sk"), ONVIF_ORIGINAL, "DURATION", "ACTIVE", 1L, null,
            occurredAt, occurredAt, occurredAt, occurredAt, null, null,
            null, null, null, seq, scope, occurredAt);
    }

    private static EventSignalRow gbTriggerSignal(String signalId, String sourceId, String dedupKey,
                                                  String eventId, String receivedAt) {
        return new EventSignalRow(
            signalId, sourceId, dedupKey, receivedAt, "CREATED", eventId, 1L,
            null, "TRIGGER", null, GB_ORIGINAL, receivedAt, null, null, null, null, null, "attr1");
    }

    private static String hex32(String seed) {
        String base = seed.replaceAll("[^0-9a-f]", "a");
        return (base + "0".repeat(32)).substring(0, 32);
    }

    private static String hex64(String seed) {
        String base = seed.replaceAll("[^0-9a-f]", "b");
        return (base + "0".repeat(64)).substring(0, 64);
    }
}
