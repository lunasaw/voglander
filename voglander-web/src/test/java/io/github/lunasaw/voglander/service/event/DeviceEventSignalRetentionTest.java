package io.github.lunasaw.voglander.service.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.manager.event.DeviceEventRetentionManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventRetentionManager.RetentionBatchResult;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSignalRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSourceStateRow;
import io.github.lunasaw.voglander.service.event.DeviceEventSignalRetentionScheduler.RetentionRunResult;
import io.github.lunasaw.voglander.service.event.DeviceEventSignalRetentionScheduler.RunStatus;

@DisplayName("PR-3 D07 & D09 — tb_event_signal 明细保留清理调度、时钟回跳保护、配置门禁与 Redis 锁")
class DeviceEventSignalRetentionTest {

    private static final String SITE_ID = "site-shanghai-01";
    private static final String SRC_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String EV_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String ONVIF_ORIGINAL = "ONVIF/http://www.onvif.org/ver10/topics/RuleEngine/CellMotionDetector/Motion";
    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00.000000000Z");

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private DeviceEventStore store;
    private DeviceEventRetentionManager retentionManager;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("device-event-retention.db").toAbsolutePath() + "?busy_timeout=10000");

        SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", ds);
        initializer.initSchemaIfEmpty();

        jdbc = new JdbcTemplate(ds);
        store = new DeviceEventStore(jdbc);
        retentionManager = new DeviceEventRetentionManager(store);

        // Seed parent source & event for signal FK integrity.
        String baseTs = "2026-01-01T00:00:00.000000000Z";
        store.executeInWriteTransaction(() -> {
            store.insertSource(new EventSourceStateRow(
                SRC_ID, SITE_ID, "ONVIF", "motion.detected", "dev-01", null, null,
                "11111111111111111111111111111111", null, "c".repeat(64), "src1-onvif",
                "on1-seq", "LIVE", 1, 1L, "1", "scope-1", baseTs, null, null, 1L, baseTs));
            store.insertEvent(new EventRow(
                EV_ID, SRC_ID, SITE_ID, "ONVIF", "motion.detected", "dev-01", null, null,
                "Gate", null, "d".repeat(64), ONVIF_ORIGINAL, "DURATION", "ACTIVE", 1L, null,
                baseTs, baseTs, baseTs, baseTs, null, null, null, null, null, "1", "scope-1", baseTs));
            return null;
        });
    }

    @Test
    void disablingSseDoesNotPermitMultiNodeCleanupWithALocalBus() {
        String id = hex32("6001");
        insertFullOnvifSignal(id, hex64("6001"), formatUtc30(Instant.now().minus(10, ChronoUnit.DAYS)),
            "OBSERVED", EV_ID, 1L, "10");
        DeviceEventRetentionProperties props = new DeviceEventRetentionProperties();
        props.setSignalDetailRetentionDays("7");
        try (var context = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("voglander.event.deployment-mode=multi-node", "sse.type=local",
                "voglander.event.sse.enabled=false").applyTo(context);
            context.registerBean(DeviceEventRetentionManager.class, () -> retentionManager);
            context.registerBean(DeviceEventRetentionProperties.class, () -> props);
            context.getBeanFactory().registerSingleton("redisLockUtil", new FakeRawKeyRedis().lockUtil);
            context.register(DeviceEventSignalRetentionScheduler.class);
            context.refresh();
            RetentionRunResult result = context.getBean(DeviceEventSignalRetentionScheduler.class).runOnce();
            assertEquals(0, result.batchesExecuted());
            assertNull(store.findSignalById(id).orElseThrow().detailClearedAt());
        }
    }

    @Test
    void lossOfLockImmediatelyAfterFirstCommitStopsEvenBeforeHalfTtl() {
        String time = formatUtc30(NOW.minus(10, ChronoUnit.DAYS));
        insertFullOnvifSignal(hex32("6002"), hex64("6002"), time, "OBSERVED", EV_ID, 1L, "11");
        insertFullOnvifSignal(hex32("6003"), hex64("6003"), time, "OBSERVED", EV_ID, 1L, "12");
        DeviceEventRetentionProperties props = new DeviceEventRetentionProperties();
        props.setSignalDetailRetentionDays("7");
        props.setSignalDetailRetentionBatchSize(1);
        FakeRawKeyRedis redis = new FakeRawKeyRedis();
        DeviceEventRetentionManager interrupted = new DeviceEventRetentionManager(store) {
            @Override
            public RetentionBatchResult clearSignalDetailsBatch(Instant now, Instant cutoff, int batchSize) {
                RetentionBatchResult batch = super.clearSignalDetailsBatch(now, cutoff, batchSize);
                redis.store.put(DeviceEventSignalRetentionScheduler.LOCK_KEY, "successor-node");
                return batch;
            }
        };
        RetentionRunResult result = new DeviceEventSignalRetentionScheduler(
            interrupted, props, redis.lockUtil, true, Clock.fixed(NOW, ZoneOffset.UTC)).runOnce();
        assertEquals(RunStatus.STOPPED_LEASE_LOST, result.status());
        assertEquals(1, result.batchesExecuted());
        assertEquals(1, result.totalCleared());
        assertEquals("successor-node", redis.store.get(DeviceEventSignalRetentionScheduler.LOCK_KEY));
    }

    @Test
    @DisplayName("D07 — 仅清理 received_at < cutoff 的10列明细，保留7列永久去重凭据，重跑幂等且时钟回跳不破坏约束")
    void d07ClearsOnlyStrictlyExpiredSignalsPreservesPermanentColumnsAndGuardsClockRollback() {
        Instant cutoff = NOW.minus(7, ChronoUnit.DAYS);
        String beforeCutoff = formatUtc30(cutoff.minusNanos(1)); // strictly < cutoff
        String equalCutoff = formatUtc30(cutoff);                // == cutoff (must NOT be cleared)
        String afterCutoff = formatUtc30(cutoff.plusNanos(1));   // > cutoff  (must NOT be cleared)

        String sigBefore = hex32("1001");
        String sigEqual = hex32("1002");
        String sigAfter = hex32("1003");
        insertFullOnvifSignal(sigBefore, hex64("dk1"), beforeCutoff, "OBSERVED", EV_ID, 1L, "10");
        insertFullOnvifSignal(sigEqual, hex64("dk2"), equalCutoff, "OBSERVED", EV_ID, 1L, "11");
        insertFullOnvifSignal(sigAfter, hex64("dk3"), afterCutoff, "OBSERVED", EV_ID, 1L, "12");

        DeviceEventRetentionProperties props = new DeviceEventRetentionProperties();
        props.setSignalDetailRetentionDays("7");
        DeviceEventSignalRetentionScheduler scheduler = new DeviceEventSignalRetentionScheduler(
            retentionManager, props, null, false, Clock.fixed(NOW, ZoneOffset.UTC));

        RetentionRunResult first = scheduler.runOnce();
        assertEquals(RunStatus.COMPLETED, first.status());
        assertEquals(1, first.totalCleared());
        assertEquals(0, first.totalSkippedClockRollback());
        assertFalse(first.stoppedByTimeLimit());

        // All 3 rows MUST still exist (never deleted).
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal", Integer.class));

        // sigBefore: 7 permanent columns preserved, detail_cleared_at = NOW, all 10 detail columns NULL.
        EventSignalRow clearedRow = store.findSignalById(sigBefore).orElseThrow();
        assertEquals(sigBefore, clearedRow.signalId());
        assertEquals(SRC_ID, clearedRow.sourceId());
        assertEquals(hex64("dk1"), clearedRow.dedupKey());
        assertEquals(beforeCutoff, clearedRow.receivedAt());
        assertEquals("OBSERVED", clearedRow.outcome());
        assertEquals(EV_ID, clearedRow.eventId());
        assertEquals(1L, clearedRow.eventRevision());
        assertEquals(formatUtc30(NOW), clearedRow.detailClearedAt());
        assertNull(clearedRow.signalType());
        assertNull(clearedRow.active());
        assertNull(clearedRow.originalType());
        assertNull(clearedRow.occurredAt());
        assertNull(clearedRow.subscriptionEpoch());
        assertNull(clearedRow.sourceNotificationId());
        assertNull(clearedRow.sourceEventId());
        assertNull(clearedRow.sourceSequence());
        assertNull(clearedRow.sequenceScope());
        assertNull(clearedRow.attributesText());

        // sigEqual and sigAfter: completely untouched!
        for (String untouchedId : List.of(sigEqual, sigAfter)) {
            EventSignalRow untouched = store.findSignalById(untouchedId).orElseThrow();
            assertNull(untouched.detailClearedAt());
            assertEquals("ACTIVE", untouched.signalType());
            assertEquals(1, untouched.active());
            assertEquals(ONVIF_ORIGINAL, untouched.originalType());
            assertNotNull(untouched.attributesText());
        }

        // Re-run at later clock: idempotent, does not alter sigBefore's detail_cleared_at or clear sigAfter.
        DeviceEventSignalRetentionScheduler rerunSameTime = new DeviceEventSignalRetentionScheduler(
            retentionManager, props, null, false, Clock.fixed(NOW, ZoneOffset.UTC));
        RetentionRunResult second = rerunSameTime.runOnce();
        assertEquals(RunStatus.COMPLETED, second.status());
        assertEquals(0, second.totalCleared());
        assertEquals(formatUtc30(NOW), store.findSignalById(sigBefore).orElseThrow().detailClearedAt());

        // Clock rollback guard:
        // (a) Direct SQL violating detail_cleared_at >= received_at MUST be rejected by ck_sg_detail.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            UPDATE tb_event_signal
            SET detail_cleared_at = ?, signal_type = NULL, active = NULL, original_type = NULL,
                occurred_at = NULL, subscription_epoch = NULL, source_notification_id = NULL,
                source_event_id = NULL, source_sequence = NULL, sequence_scope = NULL, attributes_text = NULL
            WHERE signal_id = ?
            """, formatUtc30(cutoff.minusSeconds(60)), sigEqual));

        // (b) Batch execution when clock rolled back below sigAfter's received_at skips sigAfter cleanly
        //     without throwing, while still clearing an eligible older row in the same batch!
        String sigOlderValid = hex32("1004");
        Instant olderTime = cutoff.minus(2, ChronoUnit.DAYS);
        insertFullOnvifSignal(sigOlderValid, hex64("dk4"), formatUtc30(olderTime), "OBSERVED", EV_ID, 1L, "13");
        // rolledBackNow is >= sigOlderValid (can clear) and < sigEqual (clock rollback -> must skip!)
        Instant rolledBackNow = cutoff.minus(1, ChronoUnit.DAYS);
        Instant wideCutoff = cutoff.plus(1, ChronoUnit.DAYS);
        RetentionBatchResult rollbackBatch = retentionManager.clearSignalDetailsBatch(rolledBackNow, wideCutoff, 500);
        assertEquals(3, rollbackBatch.selected()); // sigOlderValid, sigEqual, sigAfter
        assertEquals(1, rollbackBatch.cleared());  // only sigOlderValid
        assertEquals(2, rollbackBatch.skippedClockRollback()); // sigEqual & sigAfter safely skipped!
        assertEquals(formatUtc30(rolledBackNow), store.findSignalById(sigOlderValid).orElseThrow().detailClearedAt());
        assertNull(store.findSignalById(sigEqual).orElseThrow().detailClearedAt());
        assertNull(store.findSignalById(sigAfter).orElseThrow().detailClearedAt());
    }

    @Test
    @DisplayName("D09 — 注解与配置门禁：启动不立即清理、未配置暂停、非法值拒绝、周期缩/扩生效不恢复已清明细")
    void d09ConfigValidationStartupDelayAndRetentionWindowChanges() throws Exception {
        // 1. Verify @TechnicalScheduler(MAINTENANCE) & @Scheduled initialDelayString prevents immediate startup cleanup.
        TechnicalScheduler ts = DeviceEventSignalRetentionScheduler.class.getAnnotation(TechnicalScheduler.class);
        assertNotNull(ts);
        assertEquals(TechnicalScheduler.Category.MAINTENANCE, ts.category());
        Method scheduledMethod = DeviceEventSignalRetentionScheduler.class.getMethod("cleanupExpiredSignalDetails");
        Scheduled scheduled = scheduledMethod.getAnnotation(Scheduled.class);
        assertNotNull(scheduled);
        assertEquals("${voglander.event.signal-detail-retention-interval:15m}", scheduled.initialDelayString());
        assertEquals("${voglander.event.signal-detail-retention-interval:15m}", scheduled.fixedDelayString());

        String sig20d = hex32("2001");
        String sig5d = hex32("2002");
        insertFullOnvifSignal(sig20d, hex64("e1"), formatUtc30(NOW.minus(20, ChronoUnit.DAYS)), "OBSERVED", EV_ID, 1L, "20");
        insertFullOnvifSignal(sig5d, hex64("e2"), formatUtc30(NOW.minus(5, ChronoUnit.DAYS)), "OBSERVED", EV_ID, 1L, "21");

        // 2. Unset (null / empty) pauses cleanup.
        for (String unset : new String[] {null, ""}) {
            DeviceEventRetentionProperties props = new DeviceEventRetentionProperties();
            props.setSignalDetailRetentionDays(unset);
            RetentionRunResult res = new DeviceEventSignalRetentionScheduler(
                retentionManager, props, null, false, Clock.fixed(NOW, ZoneOffset.UTC)).runOnce();
            assertEquals(RunStatus.PAUSED_UNSET, res.status());
            assertEquals(0, res.totalCleared());
        }

        // 3. Invalid retention-days values are rejected without clearing anything.
        for (String invalid : List.of("0", "-1", "-5", "abc", "1.5", "   ", "+7", "999999999999999999")) {
            DeviceEventRetentionProperties props = new DeviceEventRetentionProperties();
            props.setSignalDetailRetentionDays(invalid);
            RetentionRunResult res = new DeviceEventSignalRetentionScheduler(
                retentionManager, props, null, false, Clock.fixed(NOW, ZoneOffset.UTC)).runOnce();
            assertEquals(RunStatus.INVALID_CONFIG, res.status(), "must reject invalid days=" + invalid);
            assertEquals(0, res.totalCleared());
        }

        // 4. Invalid interval / batchSize / maxDuration are rejected.
        DeviceEventRetentionProperties badInterval = new DeviceEventRetentionProperties();
        badInterval.setSignalDetailRetentionDays("7");
        badInterval.setSignalDetailRetentionInterval(Duration.ZERO);
        assertEquals(RunStatus.INVALID_CONFIG, new DeviceEventSignalRetentionScheduler(
            retentionManager, badInterval, null, false, Clock.fixed(NOW, ZoneOffset.UTC)).runOnce().status());

        DeviceEventRetentionProperties badBatch = new DeviceEventRetentionProperties();
        badBatch.setSignalDetailRetentionDays("7");
        badBatch.setSignalDetailRetentionBatchSize(0);
        assertEquals(RunStatus.INVALID_CONFIG, new DeviceEventSignalRetentionScheduler(
            retentionManager, badBatch, null, false, Clock.fixed(NOW, ZoneOffset.UTC)).runOnce().status());

        DeviceEventRetentionProperties badMaxDur = new DeviceEventRetentionProperties();
        badMaxDur.setSignalDetailRetentionDays("7");
        badMaxDur.setSignalDetailRetentionMaxDuration(Duration.ofSeconds(-1));
        assertEquals(RunStatus.INVALID_CONFIG, new DeviceEventSignalRetentionScheduler(
            retentionManager, badMaxDur, null, false, Clock.fixed(NOW, ZoneOffset.UTC)).runOnce().status());

        assertNull(store.findSignalById(sig20d).orElseThrow().detailClearedAt());
        assertNull(store.findSignalById(sig5d).orElseThrow().detailClearedAt());

        // 5. Shorten to 10 days -> clears sig20d only; extend to 90 days -> does NOT restore sig20d and keeps sig5d.
        DeviceEventRetentionProperties props = new DeviceEventRetentionProperties();
        props.setSignalDetailRetentionDays("10");
        DeviceEventSignalRetentionScheduler scheduler = new DeviceEventSignalRetentionScheduler(
            retentionManager, props, null, false, Clock.fixed(NOW, ZoneOffset.UTC));
        RetentionRunResult shortened = scheduler.runOnce();
        assertEquals(1, shortened.totalCleared());
        assertNotNull(store.findSignalById(sig20d).orElseThrow().detailClearedAt());
        assertNull(store.findSignalById(sig5d).orElseThrow().detailClearedAt());

        props.setSignalDetailRetentionDays("90");
        RetentionRunResult extended = scheduler.runOnce();
        assertEquals(0, extended.totalCleared());
        assertNotNull(store.findSignalById(sig20d).orElseThrow().detailClearedAt());
        assertNull(store.findSignalById(sig20d).orElseThrow().signalType());
        assertNull(store.findSignalById(sig5d).orElseThrow().detailClearedAt());
        assertNotNull(store.findSignalById(sig5d).orElseThrow().signalType());
    }

    @Test
    @DisplayName("D09 — 批大小与 30s 单轮时间上限在当前批提交后停止，下一轮继续清理剩余记录")
    void d09RespectsBatchSizeAndTimeCapStoppingCleanlyAfterCommittedBatch() {
        for (int i = 0; i < 5; i++) {
            String ts = formatUtc30(NOW.minus(10, ChronoUnit.DAYS).plusSeconds(i));
            insertFullOnvifSignal(hex32("300" + i), hex64("b" + i), ts, "OBSERVED", EV_ID, 1L, String.valueOf(30 + i));
        }

        // Controllable clock: starts at NOW; after batch 1 -> +16s (< 30s); after batch 2 -> +32s (>= 30s).
        AtomicReference<Instant> currentInstant = new AtomicReference<>(NOW);
        AtomicInteger clockReads = new AtomicInteger();
        Clock advancingClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }
            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
            @Override
            public Instant instant() {
                int read = clockReads.getAndIncrement();
                if (read == 0) {
                    return currentInstant.get();
                }
                if (read == 1) {
                    return currentInstant.get().plusSeconds(16);
                }
                return currentInstant.get().plusSeconds(32);
            }
        };

        DeviceEventRetentionProperties props = new DeviceEventRetentionProperties();
        props.setSignalDetailRetentionDays("7");
        props.setSignalDetailRetentionBatchSize(2);
        props.setSignalDetailRetentionMaxDuration(Duration.ofSeconds(30));

        DeviceEventSignalRetentionScheduler scheduler = new DeviceEventSignalRetentionScheduler(
            retentionManager, props, null, false, advancingClock);

        RetentionRunResult round1 = scheduler.runOnce();
        assertEquals(RunStatus.COMPLETED, round1.status());
        assertEquals(2, round1.batchesExecuted());
        assertEquals(4, round1.totalCleared());
        assertTrue(round1.stoppedByTimeLimit());

        // 4 rows committed as cleared, 5th still pending.
        assertEquals(4, jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_event_signal WHERE detail_cleared_at IS NOT NULL", Integer.class));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_event_signal WHERE detail_cleared_at IS NULL", Integer.class));

        // Next round finishes the 5th signal.
        DeviceEventSignalRetentionScheduler round2Scheduler = new DeviceEventSignalRetentionScheduler(
            retentionManager, props, null, false, Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC));
        RetentionRunResult round2 = round2Scheduler.runOnce();
        assertEquals(RunStatus.COMPLETED, round2.status());
        assertEquals(1, round2.batchesExecuted());
        assertEquals(1, round2.totalCleared());
        assertFalse(round2.stoppedByTimeLimit());
        assertEquals(5, jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_event_signal WHERE detail_cleared_at IS NOT NULL", Integer.class));
    }

    @Test
    @DisplayName("D09 — Redis 模式使用原始业务键 voglander:event:signal-retention，跨多批短事务持锁续租，并发节点跳过")
    void d09RedisModeUsesRawBusinessKeyHoldsAcrossBatchesRenewsAndSkipsContention() {
        for (int i = 0; i < 4; i++) {
            String ts = formatUtc30(NOW.minus(10, ChronoUnit.DAYS).plusSeconds(i));
            insertFullOnvifSignal(hex32("400" + i), hex64("r" + i), ts, "OBSERVED", EV_ID, 1L, String.valueOf(40 + i));
        }

        // Fake Redis backing RedisLockUtil with exact raw-key storage, owner-checked Lua unlock, and owner-checked renew.
        FakeRawKeyRedis redis = new FakeRawKeyRedis();

        // 1. Contention: another node holds raw key "voglander:event:signal-retention" -> scheduler skips.
        redis.store.put(DeviceEventSignalRetentionScheduler.LOCK_KEY, "other-node-token");
        DeviceEventRetentionProperties props = new DeviceEventRetentionProperties();
        props.setSignalDetailRetentionDays("7");
        props.setSignalDetailRetentionBatchSize(1);
        props.setSignalDetailRetentionMaxDuration(Duration.ofSeconds(120));

        DeviceEventSignalRetentionScheduler contended = new DeviceEventSignalRetentionScheduler(
            retentionManager, props, redis.lockUtil, true, Clock.fixed(NOW, ZoneOffset.UTC));
        RetentionRunResult skipped = contended.runOnce();
        assertEquals(RunStatus.SKIPPED_LOCK_CONTENTION, skipped.status());
        assertEquals(0, skipped.totalCleared());
        assertEquals("other-node-token", redis.store.get(DeviceEventSignalRetentionScheduler.LOCK_KEY));
        redis.store.clear();

        // 2. Wrap retentionManager to assert lock is STILL held on raw key during EVERY batch (never released by REQUIRES_NEW)!
        AtomicInteger batchesWhileLockHeld = new AtomicInteger();
        DeviceEventRetentionManager assertingManager = new DeviceEventRetentionManager(store) {
            @Override
            public RetentionBatchResult clearSignalDetailsBatch(Instant now, Instant cutoff, int batchSize) {
                assertTrue(redis.store.containsKey(DeviceEventSignalRetentionScheduler.LOCK_KEY),
                    "Outer raw Redis lock must remain held across every short batch transaction");
                assertFalse(redis.store.keySet().stream().anyMatch(k -> k.startsWith("DCS_LOCK_")),
                    "Must use raw business key without DCS_LOCK_ prefix");
                batchesWhileLockHeld.incrementAndGet();
                return super.clearSignalDetailsBatch(now, cutoff, batchSize);
            }
        };

        // Advance clock by 35s after batch 1 (exceeds half of 60s TTL -> triggers in-loop lease renewal!)
        // while staying below maxDuration = 120s so all 4 batches complete under one renewed lock.
        AtomicInteger redisClockStep = new AtomicInteger();
        Clock redisRenewClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }
            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
            @Override
            public Instant instant() {
                int step = redisClockStep.getAndIncrement();
                return NOW.plusSeconds(step * 35L);
            }
        };

        props.setSignalDetailRetentionMaxDuration(Duration.ofSeconds(180));
        DeviceEventSignalRetentionScheduler runner = new DeviceEventSignalRetentionScheduler(
            assertingManager, props, redis.lockUtil, true, redisRenewClock);
        RetentionRunResult result = runner.runOnce();
        assertEquals(RunStatus.COMPLETED, result.status());
        assertEquals(4, result.totalCleared());
        assertEquals(5, batchesWhileLockHeld.get()); // 4 full batches of 1 + final empty batch of 0
        assertFalse(redis.store.containsKey(DeviceEventSignalRetentionScheduler.LOCK_KEY),
            "Lock must be released in finally after round completes");
        assertEquals(1, redis.acquireCount.get());
        assertTrue(redis.renewCount.get() >= 3, "Expected in-loop lease renewals across batches, got " + redis.renewCount.get());
        assertEquals(1, redis.unlockCount.get());

        // 3. Explicit raw-key WriteLock.renew() verifies owner-checked renewal & stolen-lock rejection,
        //    and in-loop renewal failure stops cleanly with STOPPED_LEASE_LOST.
        int renewalsBefore = redis.renewCount.get();
        RedisLockUtil.WriteLock held = redis.lockUtil.tryAcquireBusinessKey(
            DeviceEventSignalRetentionScheduler.LOCK_KEY, 60);
        assertNotNull(held);
        assertTrue(held.renew(60));
        assertEquals(renewalsBefore + 1, redis.renewCount.get());
        // Simulate another owner taking over -> renew must return false!
        redis.store.put(DeviceEventSignalRetentionScheduler.LOCK_KEY, "stolen-by-other-node");
        assertFalse(held.renew(60));
        held.close();
        // Owner-checked unlock must NOT delete another owner's key.
        assertEquals("stolen-by-other-node", redis.store.get(DeviceEventSignalRetentionScheduler.LOCK_KEY));
        redis.store.clear();

        // In-loop lease loss: seed 2 signals, steal lock during batch 1 -> renewal fails -> STOPPED_LEASE_LOST.
        insertFullOnvifSignal(hex32("4010"), hex64("a10"), formatUtc30(NOW.minus(10, ChronoUnit.DAYS)), "OBSERVED", EV_ID, 1L, "50");
        insertFullOnvifSignal(hex32("4011"), hex64("a11"), formatUtc30(NOW.minus(10, ChronoUnit.DAYS).plusSeconds(1)), "OBSERVED", EV_ID, 1L, "51");
        DeviceEventRetentionManager stealDuringBatch1 = new DeviceEventRetentionManager(store) {
            @Override
            public RetentionBatchResult clearSignalDetailsBatch(Instant now, Instant cutoff, int batchSize) {
                RetentionBatchResult batch = super.clearSignalDetailsBatch(now, cutoff, batchSize);
                redis.store.put(DeviceEventSignalRetentionScheduler.LOCK_KEY, "successor-node");
                return batch;
            }
        };
        AtomicInteger leaseLossStep = new AtomicInteger();
        Clock leaseLossClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return NOW.plusSeconds(leaseLossStep.getAndIncrement() * 35L); }
        };
        RetentionRunResult lostLease = new DeviceEventSignalRetentionScheduler(
            stealDuringBatch1, props, redis.lockUtil, true, leaseLossClock).runOnce();
        assertEquals(RunStatus.STOPPED_LEASE_LOST, lostLease.status());
        assertEquals(1, lostLease.batchesExecuted());
        assertEquals(1, lostLease.totalCleared());
        assertEquals("successor-node", redis.store.get(DeviceEventSignalRetentionScheduler.LOCK_KEY));

        // 4. Redis mode without RedisLockUtil fails closed.
        DeviceEventSignalRetentionScheduler missingRedis = new DeviceEventSignalRetentionScheduler(
            retentionManager, props, null, true, Clock.fixed(NOW, ZoneOffset.UTC));
        assertEquals(RunStatus.SKIPPED_REDIS_UNAVAILABLE, missingRedis.runOnce().status());
    }

    private void insertFullOnvifSignal(String signalId, String dedupKey, String receivedAt,
                                       String outcome, String eventId, long eventRevision, String seq) {
        store.insertSignal(new EventSignalRow(
            signalId, SRC_ID, dedupKey, receivedAt, outcome, eventId, eventRevision,
            null, "ACTIVE", 1, ONVIF_ORIGINAL, receivedAt, "sub-epoch-1",
            "notif-" + seq, "src-ev-" + seq, seq, "scope-1", "attr1-payload"));
    }

    private static String formatUtc30(Instant instant) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.nnnnnnnnn'Z'", java.util.Locale.ROOT)
            .withZone(ZoneOffset.UTC)
            .format(instant);
    }

    private static String hex32(String seed) {
        String base = seed.replaceAll("[^0-9a-f]", "a");
        return (base + "0".repeat(32)).substring(0, 32);
    }

    private static String hex64(String seed) {
        String base = seed.replaceAll("[^0-9a-f]", "b");
        return (base + "0".repeat(64)).substring(0, 64);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static final class FakeRawKeyRedis {
        final Map<String, String> store = new ConcurrentHashMap<>();
        final AtomicInteger acquireCount = new AtomicInteger();
        final AtomicInteger unlockCount = new AtomicInteger();
        final AtomicInteger renewCount = new AtomicInteger();
        final RedisLockUtil lockUtil;

        FakeRawKeyRedis() {
            RedisTemplate template = mock(RedisTemplate.class);
            ValueOperations valueOps = mock(ValueOperations.class);
            when(template.opsForValue()).thenReturn(valueOps);
            when(template.getKeySerializer()).thenReturn(RedisSerializer.string());
            when(template.getValueSerializer()).thenReturn(RedisSerializer.string());

            when(valueOps.setIfAbsent(anyString(), anyString(), any(long.class), eq(TimeUnit.SECONDS)))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(0);
                    String val = inv.getArgument(1);
                    boolean ok = store.putIfAbsent(key, val) == null;
                    if (ok) {
                        acquireCount.incrementAndGet();
                    }
                    return ok;
                });

            // Unlock Lua script via RedisCache.executeLuaScript(script, keys, value)
            when(template.execute(any(RedisScript.class), anyList(), any()))
                .thenAnswer(inv -> {
                    List<String> keys = inv.getArgument(1);
                    String key = keys.get(0);
                    Object arg = inv.getArgument(2);
                    String expected = arg instanceof Object[] arr ? String.valueOf(arr[0]) : String.valueOf(arg);
                    boolean removed = store.remove(key, expected);
                    if (removed) {
                        unlockCount.incrementAndGet();
                    }
                    return removed ? 1L : 0L;
                });

            // Renew Lua script via RedisCache.executeLuaWithSerializedArguments(script, keys, ownerBytes, ttlBytes)
            when(template.execute(any(RedisScript.class), any(RedisSerializer.class), any(), anyList(), any(), any()))
                .thenAnswer(inv -> {
                    List<String> keys = inv.getArgument(3);
                    byte[] ownerBytes = inv.getArgument(4);
                    byte[] ttlBytes = inv.getArgument(5);
                    assertEquals("60", new String(ttlBytes, StandardCharsets.UTF_8),
                        "Renew Lua script must pass raw UTF-8 TTL bytes \"60\"");
                    String key = keys.get(0);
                    String owner = new String(ownerBytes, StandardCharsets.UTF_8);
                    boolean matched = owner.equals(store.get(key));
                    if (matched) {
                        renewCount.incrementAndGet();
                    }
                    return matched ? 1L : 0L;
                });

            RedisCache cache = new RedisCache();
            cache.redisTemplate = template;
            this.lockUtil = new RedisLockUtil();
            ReflectionTestUtils.setField(this.lockUtil, "redisCache", cache);
        }
    }
}
