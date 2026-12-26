package io.github.lunasaw.voglander.manager.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.CannotCreateTransactionException;

import io.github.lunasaw.voglander.client.domain.event.ActiveSubscription;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionWrite;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventPageDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventQueryDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalGapControl;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ChannelScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ScopeMode;
import io.github.lunasaw.voglander.client.service.event.EventSourceRegistry;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventSignalOutcomeEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSignalRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSourceStateRow;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;

@DisplayName("PR-4 State Machine & TX — E01-E12/E14-E18/E20/E22-E26/E28-E29 与 D02-D06/D08/D10-D13")
class DeviceEventStateMachineAndTxTest {

    private static final String SITE_ID = "site-shanghai-01";
    private static final String GB_DEV = "34020000001320000011";
    private static final String GB_CH = "34020000001320000001";
    private static final String ONVIF_DEV = "onvif-cam-01";
    private static final String ONVIF_CH = "onvif-ch-01";
    private static final Instant BASE_NOW = Instant.parse("2026-12-25T10:00:00Z");
    private static final List<NameValuePair> LOCKED_SOURCES = List.of(
        new NameValuePair("Rule", "MyMotionDetectorRule"),
        new NameValuePair("VideoSourceConfigurationToken", "VSC_1")
    );
    private static final String LOCKED_SKEY1 =
        "3f497f295c1720f7ef33210db5bba8fd8ce1a124ac287a7c04f2c92051ffbb39";

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private DeviceEventStore store;
    private EventRegistrationIdentityManager regManager;
    private LeaseAwareRegistry registry;
    private DeviceEventCanonicalCodec codec;
    private DeviceEventClockValidator clockValidator;
    private DeviceEventStateMachine stateMachine;
    private DeviceEventDiagnostics diagnostics;
    private List<DeviceEventCommittedAppEvent> committedEvents;
    private List<Long> recordedBackoffs;
    private DeviceEventManager manager;
    private DeviceEventRetentionManager retentionManager;

    private ResolvedEventSource gbChannelReg;
    private ResolvedEventSource gbDeviceReg;
    private ResolvedEventSource onvifChannelReg;

    private static final class LeaseAwareRegistry implements EventSourceRegistry {
        private final EventRegistrationIdentityManager delegate;
        private final Map<String, ActiveSubscription> leases = new HashMap<>();
        private final Map<String, String> approvedGbScopes = new HashMap<>();

        @Override
        public Optional<String> approvedGbNotificationScope(ResolvedEventSource source) {
            return Optional.ofNullable(approvedGbScopes.get(source.registrationId()));
        }

        private final AtomicInteger lockedReads = new AtomicInteger();
        private ActiveSubscription wildcardLease;

        LeaseAwareRegistry(EventRegistrationIdentityManager delegate) {
            this.delegate = delegate;
        }

        void setWildcardLease(String subscriptionEpoch, Instant expiresAt) {
            this.wildcardLease = new ActiveSubscription("wildcard", subscriptionEpoch, "node-1", expiresAt);
        }

        void setLease(String sourceId, String subscriptionEpoch, Instant expiresAt) {
            this.leases.put(sourceId, new ActiveSubscription(sourceId, subscriptionEpoch, "node-1", expiresAt));
        }

        void clearLeases() {
            this.leases.clear();
            this.wildcardLease = null;
        }

        @Override
        public Optional<String> currentSiteId() {
            return delegate.currentSiteId();
        }

        @Override
        public Optional<ResolvedEventSource> resolveEventSource(String deviceId, String channelId,
                                                                String registrationId, String channelRegistrationId) {
            return delegate.resolveEventSource(deviceId, channelId, registrationId, channelRegistrationId);
        }

        @Override
        public Optional<ResolvedEventSource> resolveEventSourceForUpdate(String deviceId, String channelId,
                                                                        String registrationId, String channelRegistrationId) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            lockedReads.incrementAndGet();
            return delegate.resolveEventSourceForUpdate(deviceId, channelId, registrationId, channelRegistrationId);
        }

        @Override
        public Optional<ResolvedEventSource> resolveCurrentEventSource(String protocol, String deviceId, String channelId) {
            return delegate.resolveCurrentEventSource(protocol, deviceId, channelId);
        }

        @Override
        public Optional<SubscriptionWrite.Window> authorizeSubscription(SubscriptionWrite write) {
            ActiveSubscription fixture = write.lookup() instanceof SubscriptionWrite.StoredSource stored
                ? leases.getOrDefault(stored.sourceId(), wildcardLease) : wildcardLease;
            return Optional.ofNullable(fixture).map(lease -> new SubscriptionWrite.Window(
                lease.subscriptionEpoch(), write.processingTime(), lease.leaseExpiresAt()));
        }

        @Override
        public Optional<ActiveSubscription> currentSubscription(String sourceId) {
            ActiveSubscription exact = leases.get(sourceId);
            if (exact != null) {
                return Optional.of(exact);
            }
            return Optional.ofNullable(wildcardLease);
        }
    }

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("device-event-tx.db").toAbsolutePath() + "?busy_timeout=10000");

        SqliteSchemaInitializer init = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(init, "dataSource", ds);
        init.initSchemaIfEmpty();

        jdbc = new JdbcTemplate(ds);
        store = new DeviceEventStore(jdbc);
        EventRegistrationIdentityStore regStore = new EventRegistrationIdentityStore(jdbc);
        EventPlatformProperties props = new EventPlatformProperties();
        props.setSiteId(SITE_ID);
        Clock fixedClock = Clock.fixed(BASE_NOW, ZoneOffset.UTC);
        regManager = new EventRegistrationIdentityManager(regStore, props, fixedClock);
        registry = new LeaseAwareRegistry(regManager);
        registry.setWildcardLease("sub-epoch-1", BASE_NOW.plusSeconds(3600));

        codec = new DeviceEventCanonicalCodec();
        clockValidator = new DeviceEventClockValidator();
        stateMachine = new DeviceEventStateMachine(codec);
        diagnostics = new DeviceEventDiagnostics();
        committedEvents = new ArrayList<>();
        recordedBackoffs = new ArrayList<>();

        ApplicationEventPublisher publisher = evt -> {
            if (evt instanceof DeviceEventCommittedAppEvent committed) {
                committedEvents.add(committed);
            }
        };

        manager = new DeviceEventManager(
            store, registry, stateMachine, codec, clockValidator, diagnostics,
            publisher, fixedClock, 3, 10L, recordedBackoffs::add);
        retentionManager = new DeviceEventRetentionManager(store);

        gbDeviceReg = regManager.syncDeviceRegistration("GB28181", GB_DEV, "fp-gb-dev", ZoneId.of("Asia/Shanghai"));
        gbChannelReg = regManager.syncChannelRegistration("GB28181", GB_DEV, GB_CH, "fp-gb-ch");
        regManager.syncDeviceRegistration("ONVIF", ONVIF_DEV, "fp-onvif-dev", ZoneId.of("UTC"));
        onvifChannelReg = regManager.syncChannelRegistration("ONVIF", ONVIF_DEV, ONVIF_CH, "fp-onvif-ch");
    }

    private DeviceSignal delayedObservation() {
        return onvifSignal(DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion",
            List.of(new NameValuePair("Rule", "entrance")), DeviceSignalTypeEnum.ACTIVE, true, "Changed",
            DeviceEventDedupStrategyEnum.ON1_SEQ, "10", "scope-ep1", "2026-12-25T09:59:57Z",
            "2026-12-25T09:59:57.000000000Z", 1L, "sub-epoch-1", "movement", false);
    }

    @Test
    void delayedObservationCannotEnterAtTheExactLeaseExpiryEvenIfReceivedEarlier() {
        registry.setWildcardLease("sub-epoch-1", BASE_NOW);
        var rejected = manager.ingest(delayedObservation());
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, rejected.status());
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, rejected.diagnosticCode());
        for (String name : List.of("tb_event_source_state", "tb_event", "tb_event_signal")) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + name, Integer.class));
        }
        assertTrue(committedEvents.isEmpty());
    }

    @Test
    void unownedGapCannotCloseAnActiveObservationDuringTakeover() {
        var initial = manager.ingest(delayedObservation());
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, initial.status());
        registry.clearLeases();
        var rejected = manager.recordGap(DeviceSignalGapControl.builder().siteId(SITE_ID)
            .deviceId(ONVIF_DEV).channelId(ONVIF_CH).registrationId(onvifChannelReg.registrationId())
            .channelRegistrationId(onvifChannelReg.channelRegistrationId()).authVersion(onvifChannelReg.authVersion())
            .sourceId(initial.sourceId()).expectedCaptureEpoch(1L).subscriptionEpoch("sub-epoch-1")
            .gapReason(DeviceEventGapReasonEnum.OFFLINE).gapAt("2026-12-25T10:00:00.000000000Z").build());
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, rejected.diagnosticCode());
        assertEquals("ACTIVE", store.findEventById(initial.eventId()).orElseThrow().status());
        assertEquals(1, committedEvents.size());
    }

    @Test
    void concurrentSourceAndDedupInsertUseDriverUniqueCodeAndRetryOnlyTheirOwnTransaction() {
        String received = "2026-12-25T10:00:00.000000000Z";
        String occurred = "2026-12-25T17:59:58";
        var first = manager.ingest(gbSignal(gbDeviceReg, "11", occurred, received));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, first.status());
        for (boolean sourceRace : new boolean[] {true, false}) {
            var race = spy(store);
            var reads = new AtomicInteger();
            org.mockito.stubbing.Answer<Object> firstReadBeforeConcurrentCommit =
                invocation -> reads.incrementAndGet() == 1 ? Optional.empty() : invocation.callRealMethod();
            if (sourceRace) {
                doAnswer(firstReadBeforeConcurrentCommit).when(race).findSourceByFingerprintForUpdate(any(), any());
            } else {
                doAnswer(firstReadBeforeConcurrentCommit).when(race).findSignalByDedupKey(any(), any());
            }
            var retrying = new DeviceEventManager(race, registry, stateMachine, codec, clockValidator, diagnostics,
                event -> fail("duplicate publication"), Clock.fixed(BASE_NOW, ZoneOffset.UTC), 3, 10L, recordedBackoffs::add);
            recordedBackoffs.clear();
            var replay = retrying.ingest(gbSignal(gbDeviceReg, "11", occurred, received));
            assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, replay.status());
            assertEquals(first.eventId(), replay.eventId());
            assertEquals(List.of(10L), recordedBackoffs);
            assertEquals(2, reads.get());
            assertEquals(1L, replay.eventRevision());
        }
        assertEquals(1, committedEvents.size());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_source_state", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal", Integer.class));
    }

    @Test
    void occupiedSignalPrimaryKeyExhaustsExactlyThreeRetriesAndRollsBackTheNewEvent() {
        String id = "a".repeat(32);
        String received = "2026-12-25T10:00:00.000000000Z";
        String occurred = "2026-12-25T17:59:58";
        var first = manager.ingest(gbSignalBuilder(gbDeviceReg, "1", occurred, received).signalId(id).build());
        var second = manager.ingest(gbSignalBuilder(gbDeviceReg, "2", occurred, received).signalId(id).build());
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, first.status());
        assertEquals(DeviceSignalIngestResult.Status.RETRYABLE_FAILURE, second.status());
        assertEquals(List.of(10L, 20L, 40L), recordedBackoffs);
        assertEquals(1, committedEvents.size());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_source_state", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal", Integer.class));
        assertEquals(first.eventId(), store.findSignalById(id).orElseThrow().eventId());
    }

    @Test
    void sqliteIntegrityClassAloneDoesNotMakeCheckNotNullOrForeignKeyRetryable() {
        jdbc.execute("CREATE TABLE test_check (id INTEGER PRIMARY KEY, n INTEGER NOT NULL CHECK (n>0), "
            + "ref TEXT REFERENCES tb_event(event_id))");
        for (String row : List.of("(1,-1,NULL)", "(1,NULL,NULL)", "(1,1,'absent')")) {
            var failure = assertThrows(org.springframework.dao.DataAccessException.class,
                () -> store.executeInNewWriteTransaction(() -> jdbc.update("INSERT INTO test_check VALUES " + row)));
            assertInstanceOf(org.sqlite.SQLiteException.class, failure.getMostSpecificCause());
            assertEquals(19, ((java.sql.SQLException)failure.getMostSpecificCause()).getErrorCode());
            assertFalse(DeviceEventManager.isRetryableConcurrencyError(failure));
        }
    }

    @Test
    void transportExpiryOrEmergencyDisableBeforeCommitRollsBackAndNeverAnnounces() {
        var checks = new AtomicInteger();
        DeviceSignal signal = gbSignal(gbChannelReg, "9881", "2026-12-25T17:59:58", "2026-12-25T10:00:00.000000000Z");
        var result = manager.ingestWhileCurrent(signal, () -> checks.incrementAndGet() == 1);
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, result.status());
        assertEquals(DeviceEventDiagnosticCode.SOURCE_DRIFT, result.diagnosticCode());
        assertTrue(committedEvents.isEmpty());
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, manager.ingest(signal).status());
        assertEquals(1, committedEvents.size());
    }

    @Test
    void firstWriteAndReplayFenceTheRegistrationInsideTheirOwnTransactions() {
        DeviceSignal signal = gbSignal(gbChannelReg, "1001", "2026-12-25T17:59:58", "2026-12-25T10:00:00.000000000Z");
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, manager.ingest(signal).status());
        assertEquals(1, registry.lockedReads.get());
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, manager.ingest(signal).status());
        assertEquals(2, registry.lockedReads.get());
    }

    @Test
    @DisplayName("E01/E02/E16/D02 — GB28181 瞬时触发、重放幂等、并发首建/同键竞争与 1 秒内双独立触发")
    void gb28181InstantTriggerReplayConcurrencyAndNoMergeWindow() throws Exception {
        DeviceSignal s1 = gbSignal(gbChannelReg, "1001", "2026-12-25T17:59:58", "2026-12-25T10:00:00.000000000Z");
        DeviceSignalIngestResult r1 = manager.ingest(s1);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r1.status());
        assertEquals(DeviceEventSignalOutcomeEnum.CREATED, r1.outcome());
        assertEquals(1L, r1.eventRevision());
        assertEquals("OCCURRED", r1.eventStatus());
        assertEquals(1, committedEvents.size());
        assertEquals(DeviceEventCommittedAppEvent.ChangeType.CREATED, committedEvents.get(0).changeType());

        // E02 replay with same dedup key (even different signalId & leading-zero SN) -> DUPLICATE, no new SSE
        DeviceSignal replay = gbSignal(gbChannelReg, "0001001", "2026-12-25T17:59:58", "2026-12-25T10:00:01.000000000Z");
        DeviceSignalIngestResult r2 = manager.ingest(replay);
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, r2.status());
        assertEquals(r1.eventId(), r2.eventId());
        assertEquals(1L, r2.eventRevision());
        assertEquals(1, committedEvents.size());

        // E16: Second distinguishable trigger within 1 second -> 2 distinct INSTANT/OCCURRED events, no merge window
        DeviceSignal s2 = gbSignal(gbChannelReg, "1002", "2026-12-25T17:59:58.500", "2026-12-25T10:00:01.500000000Z");
        DeviceSignalIngestResult r3 = manager.ingest(s2);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r3.status());
        assertNotEquals(r1.eventId(), r3.eventId());
        assertEquals(2, committedEvents.size());

        // E02 / D02: Concurrent identical submission on a fresh device-level source -> 1 source, 1 event, 1 SSE
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<DeviceSignalIngestResult>> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            tasks.add(() -> {
                ready.countDown();
                start.await();
                return manager.ingest(gbSignal(gbDeviceReg, "2001", "2026-12-25T18:00:00", "2026-12-25T10:00:02.000000000Z"));
            });
        }
        List<Future<DeviceSignalIngestResult>> futures = tasks.stream().map(pool::submit).toList();
        ready.await();
        start.countDown();
        int acceptedCount = 0;
        int duplicateCount = 0;
        String eventId = null;
        for (Future<DeviceSignalIngestResult> f : futures) {
            DeviceSignalIngestResult res = f.get();
            if (res.status() == DeviceSignalIngestResult.Status.ACCEPTED) {
                acceptedCount++;
                eventId = res.eventId();
            } else if (res.status() == DeviceSignalIngestResult.Status.DUPLICATE) {
                duplicateCount++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, acceptedCount);
        assertEquals(threads - 1, duplicateCount);
        assertNotNull(eventId);
        assertEquals(3, committedEvents.size());
        var committed = committedEvents.get(2);
        assertEquals(eventId, committed.eventId());
        for (var future : futures) {
            var response = future.get();
            assertEquals(eventId, response.eventId());
            assertEquals(committed.sourceId(), response.sourceId());
            assertEquals(1L, response.eventRevision());
        }
    }

    @Test
    @DisplayName("E04/E05/E06/E07/D13 — ONVIF 双主题、版本 1->1->2->(OBSERVED=2)->3、跨毫秒 durationMs 与恢复后新激活")
    void onvifLifecycleVersionsObservedAndSubMillisecondDurationMs() {
        // E04: Both canonical ONVIF topics create distinct DURATION/ACTIVE events with distinct sourceKey
        DeviceSignal active1 = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION,
            LOCKED_SOURCES, DeviceSignalTypeEnum.ACTIVE, true, "Changed",
            DeviceEventDedupStrategyEnum.ON1_SEQ, "1", "scope-1",
            "2026-12-25T10:00:00.999900000Z", "2026-12-25T10:00:01.000000000Z", 1L, "sub-epoch-1", null, false);
        DeviceSignalIngestResult r1 = manager.ingest(active1);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r1.status());
        assertEquals(DeviceEventSignalOutcomeEnum.CREATED, r1.outcome());
        assertEquals(1L, r1.eventRevision());
        assertEquals(1, committedEvents.size());

        DeviceSignal topic2Active = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_VIDEO_SOURCE_MOTION, DeviceEventCanonicalCodec.ONVIF_PROP_STATE,
            List.of(new NameValuePair("VideoSource", "VS_1")), DeviceSignalTypeEnum.ACTIVE, true, "Changed",
            DeviceEventDedupStrategyEnum.ON1_SEQ, "1", "scope-vs-1",
            "2026-12-25T10:00:00.500000000Z", "2026-12-25T10:00:01.000000000Z", 1L, "sub-epoch-1", null, false);
        DeviceSignalIngestResult rTopic2 = manager.ingest(topic2Active);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, rTopic2.status());
        assertNotEquals(r1.sourceId(), rTopic2.sourceId());
        assertEquals(2, committedEvents.size());

        // E05: Duplicate replay with equivalent +08:00 offset -> rev stays 1, no SSE
        DeviceSignal replay = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION,
            LOCKED_SOURCES, DeviceSignalTypeEnum.ACTIVE, true, "Changed",
            DeviceEventDedupStrategyEnum.ON1_SEQ, "001", "scope-1",
            "2026-12-25T18:00:00.999900000+08:00", "2026-12-25T10:00:01.500000000Z", 1L, "sub-epoch-1", null, false);
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, manager.ingest(replay).status());
        assertEquals(2, committedEvents.size());

        // E05: Later ACTIVE advancing last_observed_at -> rev=2 (UPDATED, SSE emitted)
        DeviceSignal active2 = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION,
            LOCKED_SOURCES, DeviceSignalTypeEnum.ACTIVE, true, "Changed",
            DeviceEventDedupStrategyEnum.ON1_SEQ, "2", "scope-1",
            "2026-12-25T10:00:01.000000000Z", "2026-12-25T10:00:02.000000000Z", 1L, "sub-epoch-1", null, false);
        DeviceSignalIngestResult r2 = manager.ingest(active2);
        assertEquals(DeviceEventSignalOutcomeEnum.UPDATED, r2.outcome());
        assertEquals(r1.eventId(), r2.eventId());
        assertEquals(2L, r2.eventRevision());
        assertEquals(3, committedEvents.size());

        // Sequence-only ACTIVE (no timestamp) -> OBSERVED, rev stays 2, NO SSE!
        DeviceSignal activeObserved = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION,
            LOCKED_SOURCES, DeviceSignalTypeEnum.ACTIVE, true, "Changed",
            DeviceEventDedupStrategyEnum.ON1_SEQ, "3", "scope-1",
            null, "2026-12-25T10:00:02.500000000Z", 1L, "sub-epoch-1", null, false);
        DeviceSignalIngestResult rObs = manager.ingest(activeObserved);
        assertEquals(DeviceEventSignalOutcomeEnum.OBSERVED, rObs.outcome());
        assertEquals(2L, rObs.eventRevision());
        assertEquals(3, committedEvents.size(), "OBSERVED must NOT publish SSE");

        // E06 / D13: Explicit INACTIVE crossing sub-millisecond boundary (occurred=..00.9999, ended=..01.0001 -> durationMs=1)
        DeviceSignal inactive = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION,
            LOCKED_SOURCES, DeviceSignalTypeEnum.INACTIVE, false, "Changed",
            DeviceEventDedupStrategyEnum.ON1_SEQ, "4", "scope-1",
            "2026-12-25T10:00:01.000100000Z", "2026-12-25T10:00:03.000000000Z", 1L, "sub-epoch-1", null, false);
        DeviceSignalIngestResult rEnd = manager.ingest(inactive);
        assertEquals(DeviceEventSignalOutcomeEnum.UPDATED, rEnd.outcome());
        assertEquals(3L, rEnd.eventRevision());
        assertEquals("ENDED", rEnd.eventStatus());
        assertEquals(4, committedEvents.size());

        AuthorizedScope allScope = new AuthorizedScope(ScopeMode.ALL_IN_SITE, SITE_ID, Set.of(), Set.of(), Set.of(), Set.of());
        DeviceEventDTO endedDto = manager.getAuthorizedEvent(r1.eventId(), allScope).orElseThrow();
        assertEquals(LOCKED_SKEY1, endedDto.sourceKey());
        assertEquals("3", endedDto.revision());
        assertEquals("ENDED", endedDto.status());
        assertEquals(1L, endedDto.durationMs(), "durationMs must equal endedTime - occurredTime across sub-ms boundary");
        assertEquals(endedDto.endedTime(), endedDto.occurredTime() + endedDto.durationMs());

        // E07: Re-activation after explicit ENDED creates a NEW event ID (rev=1), old event stays ENDED
        DeviceSignal newActive = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION,
            LOCKED_SOURCES, DeviceSignalTypeEnum.ACTIVE, true, "Changed",
            DeviceEventDedupStrategyEnum.ON1_SEQ, "5", "scope-1",
            "2026-12-25T10:00:05.000000000Z", "2026-12-25T10:00:05.100000000Z", 1L, "sub-epoch-1", null, false);
        DeviceSignalIngestResult rNew = manager.ingest(newActive);
        assertEquals(DeviceEventSignalOutcomeEnum.CREATED, rNew.outcome());
        assertNotEquals(r1.eventId(), rNew.eventId());
        assertEquals(1L, rNew.eventRevision());
        assertEquals("ENDED", manager.getAuthorizedEvent(r1.eventId(), allScope).orElseThrow().status());
    }

    @Test
    @DisplayName("E08/E10/E17 — SNAPSHOT 基线同步、重复真值不建事件、先恢复后旧激活拒收、无序恢复与回拨时间保护")
    void snapshotBaselineUnorderedRecoveryAndTimestampRollbackGuard() {
        // E08 Group 1: SNAPSHOT(true) -> SNAPSHOT(true) -> ACTIVE(true) [BASELINE] -> INACTIVE(false) => 0 events, 0 SSE!
        List<NameValuePair> ruleA = List.of(new NameValuePair("Rule", "RuleE08A"));
        assertEquals(DeviceEventSignalOutcomeEnum.BASELINE, manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleA,
            DeviceSignalTypeEnum.SNAPSHOT, true, "Initialized", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "1", "s8a", "2026-12-25T10:00:01Z", "2026-12-25T10:00:01.000000000Z", 1L, "sub-epoch-1", null, false)).outcome());
        assertEquals(DeviceEventSignalOutcomeEnum.BASELINE, manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleA,
            DeviceSignalTypeEnum.SNAPSHOT, true, "Initialized", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "2", "s8a", "2026-12-25T10:00:02Z", "2026-12-25T10:00:02.000000000Z", 1L, "sub-epoch-1", null, false)).outcome());
        assertEquals(DeviceEventSignalOutcomeEnum.BASELINE, manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleA,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "3", "s8a", "2026-12-25T10:00:03Z", "2026-12-25T10:00:03.000000000Z", 1L, "sub-epoch-1", null, false)).outcome());
        DeviceSignalIngestResult unmatched = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleA,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "4", "s8a", "2026-12-25T10:00:04Z", "2026-12-25T10:00:04.000000000Z", 1L, "sub-epoch-1", null, false));
        assertEquals(DeviceEventSignalOutcomeEnum.BASELINE, unmatched.outcome());
        assertEquals(DeviceEventDiagnosticCode.UNMATCHED_RECOVERY, unmatched.diagnosticCode());
        assertEquals(0, committedEvents.size());

        // E17: Earlier ACTIVE arriving after INACTIVE -> rejected UNORDERED_INPUT, does not reopen!
        DeviceSignalIngestResult staleActive = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleA,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "3", "s8a", "2026-12-25T10:00:02.500Z", "2026-12-25T10:00:04.500000000Z", 1L, "sub-epoch-1", null, false));
        // Note: seq=3 already exists with different fact -> DEDUP_FACT_CONFLICT; try seq=2 with earlier time on new ruleB!
        List<NameValuePair> ruleB = List.of(new NameValuePair("Rule", "RuleE17B"));
        manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleB,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_TIME,
            null, null, "2026-12-25T10:00:10Z", "2026-12-25T10:00:10.000000000Z", 1L, "sub-epoch-1", null, false));
        DeviceSignalIngestResult earlierAct = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleB,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_TIME,
            null, null, "2026-12-25T10:00:08Z", "2026-12-25T10:00:11.000000000Z", 1L, "sub-epoch-1", null, false));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, earlierAct.status());
        assertEquals(DeviceEventDiagnosticCode.UNORDERED_INPUT, earlierAct.diagnosticCode());
        assertEquals(0, committedEvents.size());

        // E10: ACTIVE with untrusted device time + reliable sequence + id1 -> occurredTime=null, timeSource=RECEIVED, durationMs=null
        List<NameValuePair> ruleC = List.of(new NameValuePair("Rule", "RuleE10C"));
        DeviceSignal e10Active = DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.ONVIF)
            .siteId(SITE_ID).deviceId(ONVIF_DEV).channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId()).channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .signalType(DeviceSignalTypeEnum.ACTIVE).active(true).propertyOperation("Changed")
            .dedupStrategy(DeviceEventDedupStrategyEnum.ID1)
            .sourceNotificationScope("sub-scope").sourceNotificationId("e10-n1")
            .sourceSequence("10").sequenceScope("seq-e10")
            .captureEpoch(1L).subscriptionEpoch("sub-epoch-1")
            .receivedAt("2026-12-25T10:00:05.000000000Z")
            .rawOccurredAt("not-a-valid-date")
            .topicNamespaceUri(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE)
            .topicLocalPath(DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION)
            .stableSources(ruleC).propertyName("IsMotion")
            .build();
        DeviceSignalIngestResult e10Res = manager.ingest(e10Active);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, e10Res.status());
        assertEquals(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME, e10Res.diagnosticCode());

        AuthorizedScope allScope = new AuthorizedScope(ScopeMode.ALL_IN_SITE, SITE_ID, Set.of(), Set.of(), Set.of(), Set.of());
        DeviceEventDTO e10Dto = manager.getAuthorizedEvent(e10Res.eventId(), allScope).orElseThrow();
        assertNull(e10Dto.occurredTime());
        assertEquals("RECEIVED", e10Dto.timeSource());
        assertNull(e10Dto.durationMs());

        // Recovery without reliable sequence cannot close E10 active record!
        DeviceSignal e10UnorderedEnd = DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.ONVIF)
            .siteId(SITE_ID).deviceId(ONVIF_DEV).channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId()).channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .signalType(DeviceSignalTypeEnum.INACTIVE).active(false).propertyOperation("Changed")
            .dedupStrategy(DeviceEventDedupStrategyEnum.ID1)
            .sourceNotificationScope("sub-scope").sourceNotificationId("e10-n2")
            .captureEpoch(1L).subscriptionEpoch("sub-epoch-1")
            .receivedAt("2026-12-25T10:00:06.000000000Z")
            .rawOccurredAt("2026-12-25T10:00:06Z")
            .topicNamespaceUri(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE)
            .topicLocalPath(DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION)
            .stableSources(ruleC).propertyName("IsMotion")
            .build();
        DeviceSignalIngestResult e10EndReject = manager.ingest(e10UnorderedEnd);
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, e10EndReject.status());
        assertEquals(DeviceEventDiagnosticCode.UNORDERED_INPUT, e10EndReject.diagnosticCode());
        assertEquals("ACTIVE", manager.getAuthorizedEvent(e10Res.eventId(), allScope).orElseThrow().status());

        // Wholesale watermark + rollback test (§15): reliable sequence proves INACTIVE, rolled-back time discarded -> ENDED with endedAt=null and monotonic lastObservedAt!
        List<NameValuePair> ruleRollback = List.of(new NameValuePair("Rule", "RuleRollback"));
        DeviceSignalIngestResult rbAct = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleRollback,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "10", "rb-scope", "2026-12-25T10:00:10Z", "2026-12-25T10:00:10.000000000Z", 1L, "sub-epoch-1", null, false));
        DeviceSignalIngestResult rbEnd = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleRollback,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "11", "rb-scope", "2026-12-25T10:00:05Z", "2026-12-25T10:00:11.000000000Z", 1L, "sub-epoch-1", null, false));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, rbEnd.status());
        assertEquals("ENDED", rbEnd.eventStatus());
        assertEquals(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME, rbEnd.diagnosticCode());
        DeviceEventDTO rbDto = manager.getAuthorizedEvent(rbAct.eventId(), allScope).orElseThrow();
        assertEquals(Instant.parse("2026-12-25T10:00:10Z").toEpochMilli(), rbDto.lastObservedTime());
        assertNull(rbDto.endedTime());
        assertNull(rbDto.durationMs());
    }

    @Test
    @DisplayName("E09/E14/E20/E25/E26 — GAP 断线、旧代次拒收、A(UNKNOWN)+B(ACTIVE) 并存恢复与 MULTIPLE_ACTIVE 零写拒收")
    void gapControlStaleSubscriptionAndE26CoexistenceRecoveryAndMultipleActive() {
        List<NameValuePair> rule = List.of(new NameValuePair("Rule", "RuleE26"));

        // 1. Create event A with correlation ID "move-A"
        DeviceSignalIngestResult aCreate = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "10", "scope-ep1", "2026-12-25T10:00:01Z", "2026-12-25T10:00:01.000000000Z",
            1L, "sub-epoch-1", "move-A", false));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, aCreate.status());
        String sourceId = aCreate.sourceId();
        String eventAId = aCreate.eventId();

        // 2. E09: Confirm GAP (OFFLINE) -> A becomes UNKNOWN (rev=2, endedAt=null), capture_epoch=2, 0 rows added to tb_event_signal!
        int signalsBeforeGap = jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal WHERE source_id = ?", Integer.class, sourceId);
        DeviceSignalGapControl gap = DeviceSignalGapControl.builder()
            .siteId(SITE_ID).protocol(DeviceEventProtocolEnum.ONVIF)
            .deviceId(ONVIF_DEV).channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId()).channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .sourceId(sourceId).expectedCaptureEpoch(1L).subscriptionEpoch("sub-epoch-1")
            .gapReason(DeviceEventGapReasonEnum.OFFLINE)
            .gapAt("2026-12-25T10:00:05.000000000Z")
            .build();
        DeviceSignalIngestResult gapRes = manager.recordGap(gap);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, gapRes.status());
        assertEquals(2L, gapRes.captureEpoch());
        assertEquals("UNKNOWN", gapRes.eventStatus());
        assertEquals(2L, gapRes.eventRevision());
        assertEquals(signalsBeforeGap,
            jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal WHERE source_id = ?", Integer.class, sourceId));

        // Duplicate gap control is idempotent
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, manager.recordGap(gap).status());

        // 3. E14 / E25: Switch to new subscriptionEpoch "sub-epoch-2"; old epoch signal is rejected STALE_SUBSCRIPTION!
        registry.setLease(sourceId, "sub-epoch-2", BASE_NOW.plusSeconds(3600));
        DeviceSignalIngestResult staleSub = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "11", "scope-ep1", "2026-12-25T10:00:06Z", "2026-12-25T10:00:06.000000000Z",
            1L, "sub-epoch-1", "move-A", true));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, staleSub.status());
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, staleSub.diagnosticCode());

        // 4. Reconnect SNAPSHOT(false) in epoch 2 -> establishes LIVE baseline=0, then new ACTIVE event B (seq=100)!
        assertEquals(DeviceEventSignalOutcomeEnum.BASELINE, manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.SNAPSHOT, false, "Initialized", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "99", "scope-ep2", "2026-12-25T10:00:07Z", "2026-12-25T10:00:07.000000000Z",
            2L, "sub-epoch-2", null, false)).outcome());

        DeviceSignalIngestResult bCreate = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "100", "scope-ep2", "2026-12-25T10:00:08Z", "2026-12-25T10:00:08.000000000Z",
            2L, "sub-epoch-2", "move-B", false));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, bCreate.status());
        String eventBId = bCreate.eventId();
        assertNotEquals(eventAId, eventBId);

        // 5. E26 Part 1: ACTIVE for A arrives while B is ACTIVE -> reject MULTIPLE_ACTIVE with ZERO DB mutations & NO tb_event_signal!
        int signalsBeforeConflict = jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal WHERE source_id = ?", Integer.class, sourceId);
        int eventsPublishedBefore = committedEvents.size();
        EventSourceStateRow sourceBeforeConflict = store.findSourceById(sourceId).orElseThrow();

        DeviceSignalIngestResult multiActive = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "11", "scope-ep1", "2026-12-25T10:00:09Z", "2026-12-25T10:00:09.000000000Z",
            2L, "sub-epoch-2", "move-A", true));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, multiActive.status());
        assertEquals(DeviceEventDiagnosticCode.MULTIPLE_ACTIVE, multiActive.diagnosticCode());
        assertEquals(signalsBeforeConflict,
            jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal WHERE source_id = ?", Integer.class, sourceId));
        assertEquals(eventsPublishedBefore, committedEvents.size());
        assertEquals(sourceBeforeConflict, store.findSourceById(sourceId).orElseThrow());
        assertEquals("UNKNOWN", store.findEventById(eventAId).orElseThrow().status());
        assertEquals("ACTIVE", store.findEventById(eventBId).orElseThrow().status());

        // 6. E26 Part 2: INACTIVE for A with cross-gap reset-safe sequence (A's seq 12 > A's 10, even though < B's source seq 100!)
        DeviceSignalIngestResult aEnd = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "12", "scope-ep1", "2026-12-25T10:00:04Z", "2026-12-25T10:00:10.000000000Z",
            2L, "sub-epoch-2", "move-A", true));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, aEnd.status());
        assertEquals(DeviceEventSignalOutcomeEnum.UPDATED, aEnd.outcome());
        assertEquals(eventAId, aEnd.eventId());
        assertEquals(3L, aEnd.eventRevision());
        assertEquals("ENDED", aEnd.eventStatus());

        // Verify A is ENDED, B is STILL ACTIVE, baseline_active STILL 1, and source watermark NOT regressed (still 100 / scope-ep2)!
        EventRow rowA = store.findEventById(eventAId).orElseThrow();
        EventRow rowB = store.findEventById(eventBId).orElseThrow();
        EventSourceStateRow sourceAfterAEnd = store.findSourceById(sourceId).orElseThrow();
        assertEquals("ENDED", rowA.status());
        assertEquals(3L, rowA.revision());
        assertEquals("2026-12-25T10:00:04.000000000Z", rowA.endedAt());
        assertEquals("ACTIVE", rowB.status());
        assertEquals(1L, rowB.revision());
        assertEquals(1, sourceAfterAEnd.baselineActive());
        assertEquals("100", sourceAfterAEnd.lastSequence());
        assertEquals("scope-ep2", sourceAfterAEnd.sequenceScope());
    }

    @Test
    @DisplayName("E20 / D03 — 重连真值快照不重计、有无同次标识分别决定旧 UNKNOWN 结束与否，以及并发双 ACTIVE 仅一条活动槽")
    void e20ReconnectSnapshotTrueWithVsWithoutCorrelationAndD03ConcurrentActive() throws Exception {
        // E20 Case 1: With correlation ID & reset-safe sequence -> SNAPSHOT(true) does not create event, correlated INACTIVE ends old ID!
        List<NameValuePair> ruleCorr = List.of(new NameValuePair("Rule", "RuleE20Corr"));
        DeviceSignalIngestResult c1 = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleCorr,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "1", "e20-s1", "2026-12-25T10:00:01Z", "2026-12-25T10:00:01.000000000Z",
            1L, "sub-epoch-1", "move-e20", false));
        manager.recordGap(DeviceSignalGapControl.builder()
            .siteId(SITE_ID).protocol(DeviceEventProtocolEnum.ONVIF)
            .deviceId(ONVIF_DEV).channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId()).channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .sourceId(c1.sourceId()).expectedCaptureEpoch(1L).subscriptionEpoch("sub-epoch-1")
            .gapReason(DeviceEventGapReasonEnum.OBSERVATION_GAP)
            .gapAt("2026-12-25T10:00:02.000000000Z").build());
        registry.setLease(c1.sourceId(), "sub-epoch-e20", BASE_NOW.plusSeconds(3600));
        // Reconnect SNAPSHOT(true) -> BASELINE only, 0 new events
        assertEquals(DeviceEventSignalOutcomeEnum.BASELINE, manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleCorr,
            DeviceSignalTypeEnum.SNAPSHOT, true, "Initialized", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "2", "e20-s1", "2026-12-25T10:00:03Z", "2026-12-25T10:00:03.000000000Z",
            2L, "sub-epoch-e20", null, false)).outcome());
        // Correlated INACTIVE -> ends old UNKNOWN event ID
        DeviceSignalIngestResult endedCorr = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleCorr,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "3", "e20-s1", "2026-12-25T10:00:04Z", "2026-12-25T10:00:04.000000000Z",
            2L, "sub-epoch-e20", "move-e20", true));
        assertEquals(c1.eventId(), endedCorr.eventId());
        assertEquals("ENDED", endedCorr.eventStatus());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event WHERE source_id = ?", Integer.class, c1.sourceId()));

        // E20 Case 2: Without correlation ID -> old UNKNOWN stays UNKNOWN, recovery only updates baseline (0 new events)
        List<NameValuePair> ruleNoCorr = List.of(new NameValuePair("Rule", "RuleE20NoCorr"));
        DeviceSignalIngestResult c2 = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleNoCorr,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "1", "e20-s2", "2026-12-25T10:00:01Z", "2026-12-25T10:00:01.000000000Z",
            1L, "sub-epoch-1", null, false));
        manager.recordGap(DeviceSignalGapControl.builder()
            .siteId(SITE_ID).protocol(DeviceEventProtocolEnum.ONVIF)
            .deviceId(ONVIF_DEV).channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId()).channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .sourceId(c2.sourceId()).expectedCaptureEpoch(1L).subscriptionEpoch("sub-epoch-1")
            .gapReason(DeviceEventGapReasonEnum.OBSERVATION_GAP)
            .gapAt("2026-12-25T10:00:02.000000000Z").build());
        registry.setLease(c2.sourceId(), "sub-epoch-e20b", BASE_NOW.plusSeconds(3600));
        assertEquals(DeviceEventSignalOutcomeEnum.BASELINE, manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleNoCorr,
            DeviceSignalTypeEnum.SNAPSHOT, true, "Initialized", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "2", "e20-s2", "2026-12-25T10:00:03Z", "2026-12-25T10:00:03.000000000Z",
            2L, "sub-epoch-e20b", null, false)).outcome());
        DeviceSignalIngestResult unmatchedRec = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleNoCorr,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "3", "e20-s2", "2026-12-25T10:00:04Z", "2026-12-25T10:00:04.000000000Z",
            2L, "sub-epoch-e20b", null, false));
        assertEquals(DeviceEventSignalOutcomeEnum.BASELINE, unmatchedRec.outcome());
        assertEquals("UNKNOWN", store.findEventById(c2.eventId()).orElseThrow().status());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event WHERE source_id = ?", Integer.class, c2.sourceId()));

        // D03: Concurrent distinct ACTIVE signals on the same ONVIF source -> at most 1 ACTIVE row in tb_event!
        List<NameValuePair> ruleD03 = List.of(new NameValuePair("Rule", "RuleD03"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<DeviceSignalIngestResult> f1 = pool.submit(() -> {
            ready.countDown();
            go.await();
            return manager.ingest(onvifSignal(
                DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleD03,
                DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
                "1", "d03-s", "2026-12-25T10:00:01Z", "2026-12-25T10:00:01.000000000Z",
                1L, "sub-epoch-1", null, false));
        });
        Future<DeviceSignalIngestResult> f2 = pool.submit(() -> {
            ready.countDown();
            go.await();
            return manager.ingest(onvifSignal(
                DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", ruleD03,
                DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
                "2", "d03-s", "2026-12-25T10:00:02Z", "2026-12-25T10:00:02.000000000Z",
                1L, "sub-epoch-1", null, false));
        });
        ready.await();
        go.countDown();
        DeviceSignalIngestResult res1 = f1.get();
        DeviceSignalIngestResult res2 = f2.get();
        pool.shutdownNow();
        String d03SourceId = res1.sourceId() != null ? res1.sourceId() : res2.sourceId();
        assertNotNull(d03SourceId);
        int activeRows = jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_event WHERE source_id = ? AND active_slot = 1", Integer.class, d03SourceId);
        assertEquals(1, activeRows, "At most 1 ACTIVE event may exist per source under concurrency (D03)");
    }

    @Test
    @DisplayName("E24/D08 — dedup_strategy 不可回退、gb1 缺时间拒收 vs id1 采纳、明细清理前后 DEDUP_FACT_CONFLICT 语义")
    void dedupStrategyImmutabilityGb1VsId1AndFactConflictBeforeVsAfterDetailClear() {
        // 1. gb1 missing/untrusted AlarmTime -> REJECTED UNTRUSTED_DEVICE_TIME
        DeviceSignal gbMissingTime = gbSignal(gbChannelReg, "3001", null, "2026-12-25T10:00:00.000000000Z");
        DeviceSignalIngestResult gbReject = manager.ingest(gbMissingTime);
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, gbReject.status());
        assertEquals(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME, gbReject.diagnosticCode());

        // 2. Explicit id1 missing AlarmTime -> ACCEPTED with occurredTime=null, timeSource=RECEIVED, warning UNTRUSTED_DEVICE_TIME
        DeviceSignal gbId1 = DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.GB28181)
            .siteId(SITE_ID).deviceId(GB_DEV).channelId(null)
            .registrationId(gbDeviceReg.registrationId()).channelRegistrationId(null)
            .authVersion(gbDeviceReg.authVersion())
            .originalType(DeviceEventCanonicalCodec.GB_ORIGINAL_TYPE)
            .signalType(DeviceSignalTypeEnum.TRIGGER).active(null)
            .dedupStrategy(DeviceEventDedupStrategyEnum.ID1)
            .sourceNotificationScope("gw-id1").sourceNotificationId("notif-3002")
            .captureEpoch(1L).receivedAt("2026-12-25T10:00:00.000000000Z")
            .rawOccurredAt(null)
            .topicLocalPath("Notify.Alarm")
            .gbPacketDeviceId(GB_DEV).gbSn("3002").gbAlarmMethod("5").gbAlarmType("2")
            .build();
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, manager.ingest(gbId1).status(),
            "a first packet cannot select id1 for an unapproved adapter");
        registry.approvedGbScopes.put(gbDeviceReg.registrationId(), "other-scope");
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, manager.ingest(gbId1).status(),
            "notification scope must be attested by this registration");
        registry.approvedGbScopes.put(gbDeviceReg.registrationId(), "gw-id1");
        DeviceSignalIngestResult id1Res = manager.ingest(gbId1);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, id1Res.status());
        assertEquals(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME, id1Res.diagnosticCode());
        AuthorizedScope allScope = new AuthorizedScope(ScopeMode.ALL_IN_SITE, SITE_ID, Set.of(), Set.of(), Set.of(), Set.of());
        DeviceEventDTO id1Dto = manager.getAuthorizedEvent(id1Res.eventId(), allScope).orElseThrow();
        assertNull(id1Dto.occurredTime());
        assertEquals("RECEIVED", id1Dto.timeSource());

        // 3. Immutable dedup_strategy: attempting to switch existing id1 source to gb1 -> REJECTED SOURCE_DRIFT (NO fallback!)
        DeviceSignal switchToGb1 = gbSignal(gbDeviceReg, "3003", "2026-12-25T18:00:00", "2026-12-25T10:00:01.000000000Z");
        DeviceSignalIngestResult switchRes = manager.ingest(switchToGb1);
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, switchRes.status());
        assertEquals(DeviceEventDiagnosticCode.SOURCE_DRIFT, switchRes.diagnosticCode());

        // 4. E24: Same dedup_key with conflicting fact BEFORE detail clear -> REJECTED DEDUP_FACT_CONFLICT!
        DeviceSignal conflictingId1 = DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.GB28181)
            .siteId(SITE_ID).deviceId(GB_DEV).channelId(null)
            .registrationId(gbDeviceReg.registrationId()).channelRegistrationId(null)
            .authVersion(gbDeviceReg.authVersion())
            .originalType(DeviceEventCanonicalCodec.GB_ORIGINAL_TYPE)
            .signalType(DeviceSignalTypeEnum.TRIGGER).active(null)
            .dedupStrategy(DeviceEventDedupStrategyEnum.ID1)
            .sourceNotificationScope("gw-id1").sourceNotificationId("notif-3002")
            .captureEpoch(1L).receivedAt("2026-12-25T10:00:02.000000000Z")
            .rawOccurredAt("2026-12-25T18:00:01") // differs from original null occurredAt!
            .topicLocalPath("Notify.Alarm")
            .gbPacketDeviceId(GB_DEV).gbSn("3002").gbAlarmMethod("5").gbAlarmType("2")
            .build();
        DeviceSignalIngestResult conflictRes = manager.ingest(conflictingId1);
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, conflictRes.status());
        assertEquals(DeviceEventDiagnosticCode.DEDUP_FACT_CONFLICT, conflictRes.diagnosticCode());

        // 5. D08 / E24: Clear signal details via retention -> replaying conflicting fact is now pure (source_id, dedup_key) DUPLICATE, no backfill!
        retentionManager.clearSignalDetailsBatch(
            Instant.parse("2026-12-27T00:00:00Z"),
            Instant.parse("2026-12-26T00:00:00Z"),
            100);
        DeviceSignalIngestResult afterClear = manager.ingest(conflictingId1);
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, afterClear.status());
        assertEquals(id1Res.eventId(), afterClear.eventId());
        EventSignalRow persistedSig = store.findSignalByDedupKey(
            id1Res.sourceId(), codec.encodeId1("gw-id1", "notif-3002").sha256Hex()).orElseThrow();
        assertNotNull(persistedSig.detailClearedAt());
        assertNull(persistedSig.signalType(), "cleared signal details must NEVER be backfilled");
    }

    @Test
    @DisplayName("E18/E28/E29/D04/D11 — 写通知前注入失败完整回滚、SQLITE_BUSY 三次指数退避重试、超限无 SSE 与提交后监听异常不回滚")
    void rollbackRetryBackoffAndAfterCommitIsolation() {
        DeviceEventStore spyStore = spy(store);
        List<DeviceEventCommittedAppEvent> localEvents = new ArrayList<>();
        List<Long> localBackoffs = new ArrayList<>();
        Clock fixedClock = Clock.fixed(BASE_NOW, ZoneOffset.UTC);

        // 1. D04 / E28: Failure injected before signal insert -> full rollback (0 source, 0 event, 0 signal, 0 SSE)
        AtomicInteger failOnce = new AtomicInteger(1);
        doAnswer(inv -> {
            if (failOnce.getAndDecrement() > 0) {
                throw new DataAccessResourceFailureException("injected non-retryable failure before signal insert");
            }
            return inv.callRealMethod();
        }).when(spyStore).insertSignal(any(EventSignalRow.class));

        DeviceEventManager spyMgr = new DeviceEventManager(
            spyStore, registry, stateMachine, codec, clockValidator, diagnostics,
            e -> { if (e instanceof DeviceEventCommittedAppEvent c) localEvents.add(c); },
            fixedClock, 3, 10L, localBackoffs::add);

        DeviceSignal sig1 = gbSignal(gbChannelReg, "4001", "2026-12-25T18:00:00", "2026-12-25T10:00:01.000000000Z");
        org.junit.jupiter.api.Assertions.assertThrows(DataAccessResourceFailureException.class, () -> spyMgr.ingest(sig1));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_source_state", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal", Integer.class));
        assertEquals(0, localEvents.size());

        // Retry succeeds cleanly with 1 event & 1 SSE
        DeviceSignalIngestResult ok = spyMgr.ingest(sig1);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, ok.status());
        assertEquals(1, localEvents.size());

        // 2. E29 / D11: Transient SQLITE_BUSY fails twice, succeeds on 3rd attempt -> backoff [10, 20], 1 SSE!
        AtomicInteger busyAttempts = new AtomicInteger(0);
        DeviceEventStore busyStore = spy(store);
        doAnswer(inv -> {
            if (busyAttempts.incrementAndGet() <= 2) {
                throw new CannotCreateTransactionException("busy", new SQLException("database is locked (SQLITE_BUSY)", "HY000", 5));
            }
            return inv.callRealMethod();
        }).when(busyStore).executeInNewWriteTransaction(any());

        localBackoffs.clear();
        DeviceEventManager busyMgr = new DeviceEventManager(
            busyStore, registry, stateMachine, codec, clockValidator, diagnostics,
            e -> { if (e instanceof DeviceEventCommittedAppEvent c) localEvents.add(c); },
            fixedClock, 3, 10L, localBackoffs::add);
        DeviceSignalIngestResult retriedOk = busyMgr.ingest(
            gbSignal(gbChannelReg, "4002", "2026-12-25T18:00:01", "2026-12-25T10:00:02.000000000Z"));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, retriedOk.status());
        assertEquals(List.of(10L, 20L), localBackoffs);
        assertEquals(2, localEvents.size());

        // 3. E29: Persistent SQLITE_BUSY exhausts 3 retries -> backoff [10, 20, 40], returns RETRYABLE_FAILURE, 0 new SSE!
        localBackoffs.clear();
        DeviceEventStore alwaysBusy = spy(store);
        doAnswer(inv -> {
            throw new CannotCreateTransactionException("busy", new SQLException("SQLITE_BUSY", "HY000", 5));
        }).when(alwaysBusy).executeInNewWriteTransaction(any());
        DeviceEventManager exhaustedMgr = new DeviceEventManager(
            alwaysBusy, registry, stateMachine, codec, clockValidator, diagnostics,
            e -> { if (e instanceof DeviceEventCommittedAppEvent c) localEvents.add(c); },
            fixedClock, 3, 10L, localBackoffs::add);
        DeviceSignalIngestResult exhausted = exhaustedMgr.ingest(
            gbSignal(gbChannelReg, "4003", "2026-12-25T18:00:02", "2026-12-25T10:00:03.000000000Z"));
        assertEquals(DeviceSignalIngestResult.Status.RETRYABLE_FAILURE, exhausted.status());
        assertEquals(List.of(10L, 20L, 40L), localBackoffs);
        assertEquals(2, localEvents.size());

        // 4. E18 / E28: Post-commit SSE listener throws -> DB commit is preserved, ingest still returns ACCEPTED!
        DeviceEventManager throwingSseMgr = new DeviceEventManager(
            store, registry, stateMachine, codec, clockValidator, diagnostics,
            e -> { throw new RuntimeException("simulated SSE bus failure"); },
            fixedClock, 3, 10L, millis -> {});
        DeviceSignalIngestResult committedDespiteSseFail = throwingSseMgr.ingest(
            gbSignal(gbChannelReg, "4004", "2026-12-25T18:00:03", "2026-12-25T10:00:04.000000000Z"));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, committedDespiteSseFail.status());
        assertTrue(store.findEventById(committedDespiteSseFail.eventId()).isPresent());
    }

    @Test
    @DisplayName("E27 / 授权分页与详情 — 登记换代旧会话拒写 SOURCE_DRIFT、AuthorizedScope 过滤与 [from, to) 纳秒排序")
    void registrationDriftRejectionAndAuthorizedDtoQueries() {
        // Write 1 device-level event + 1 channel-level event in the same millisecond with different nanoseconds (D06)
        DeviceSignalIngestResult devEvt = manager.ingest(
            gbSignal(gbDeviceReg, "5001", "2026-12-25T18:00:00.000100", "2026-12-25T10:00:01.000000000Z"));
        DeviceSignalIngestResult chEvt = manager.ingest(
            gbSignal(gbChannelReg, "5002", "2026-12-25T18:00:00.000900", "2026-12-25T10:00:01.000000000Z"));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, devEvt.status());
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, chEvt.status());

        // Rotate GB device registration -> old registration/authVersion MUST be rejected with SOURCE_DRIFT!
        regManager.rotateDeviceRegistration("GB28181", GB_DEV, "fp-gb-dev-v2", ZoneId.of("Asia/Shanghai"));
        DeviceSignalIngestResult staleReg = manager.ingest(
            gbSignal(gbDeviceReg, "5003", "2026-12-25T18:00:02", "2026-12-25T10:00:02.000000000Z"));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, staleReg.status());
        assertEquals(DeviceEventDiagnosticCode.SOURCE_DRIFT, staleReg.diagnosticCode());

        // Partial channel-only scope sees ONLY the channel event (cannot see device-level event!)
        AuthorizedScope channelOnly = new AuthorizedScope(
            ScopeMode.SCOPED, SITE_ID,
            Set.of(),
            Set.of(new ChannelScope(gbChannelReg.registrationId(), gbChannelReg.channelRegistrationId())),
            Set.of(), Set.of());
        assertTrue(manager.getAuthorizedEvent(chEvt.eventId(), channelOnly).isPresent());
        assertTrue(manager.getAuthorizedEvent(devEvt.eventId(), channelOnly).isEmpty());

        DeviceEventPageDTO chPage = manager.queryAuthorizedPage(
            new DeviceEventQueryDTO(SITE_ID, null, null, null, null, null, null, null, null, 1, 20), channelOnly);
        assertEquals(1L, chPage.total());
        assertEquals(chEvt.eventId(), chPage.items().get(0).eventId());

        // Full site scope orders by full-precision nanosecond search_at DESC (chEvt .000900 before devEvt .000100)
        AuthorizedScope allScope = new AuthorizedScope(ScopeMode.ALL_IN_SITE, SITE_ID, Set.of(), Set.of(), Set.of(), Set.of());
        long fromMs = Instant.parse("2026-12-25T10:00:00Z").toEpochMilli();
        long toMs = Instant.parse("2026-12-25T10:00:01Z").toEpochMilli();
        DeviceEventPageDTO fullPage = manager.queryAuthorizedPage(
            new DeviceEventQueryDTO(SITE_ID, null, null, null, null, null, null, fromMs, toMs, 1, 20), allScope);
        assertEquals(2L, fullPage.total());
        assertEquals(chEvt.eventId(), fullPage.items().get(0).eventId());
        assertEquals(devEvt.eventId(), fullPage.items().get(1).eventId());
    }

    @Test
    @DisplayName("P1-1 — 回拨时间的 on1-seq ACTIVE/INACTIVE 重放保留 tb_event_signal.occurred_at 并返回 DUPLICATE（非 DEDUP_FACT_CONFLICT）")
    void p1RolledBackOn1SeqActiveAndInactiveReplayReturnsDuplicateNotFactConflict() {
        List<NameValuePair> rule = List.of(new NameValuePair("Rule", "RuleP1Replay"));
        DeviceSignalIngestResult act1 = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "10", "p1-scope", "2026-12-25T10:00:10Z", "2026-12-25T10:00:10.000000000Z", 1L, "sub-epoch-1", null, false));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, act1.status());

        // Rolled-back ACTIVE (seq=11, time=10:00:08 < 10:00:10) -> OBSERVED, last_observed_at stays 10:00:10, signal.occurred_at preserves 10:00:08!
        DeviceSignal rolledBackActive = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "11", "p1-scope", "2026-12-25T10:00:08Z", "2026-12-25T10:00:11.000000000Z", 1L, "sub-epoch-1", null, false);
        DeviceSignalIngestResult actRb = manager.ingest(rolledBackActive);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, actRb.status());
        assertEquals(DeviceEventSignalOutcomeEnum.OBSERVED, actRb.outcome());
        assertEquals(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME, actRb.diagnosticCode());

        // Exact replay of rolled-back ACTIVE before detail clear MUST return DUPLICATE (NOT DEDUP_FACT_CONFLICT)!
        DeviceSignalIngestResult actRbReplay = manager.ingest(rolledBackActive);
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, actRbReplay.status());
        assertEquals(act1.eventId(), actRbReplay.eventId());

        // Rolled-back INACTIVE (seq=12, time=10:00:05 < 10:00:10) -> ENDED with ended_at=null, last_observed_at=10:00:10
        DeviceSignal rolledBackInactive = onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "12", "p1-scope", "2026-12-25T10:00:05Z", "2026-12-25T10:00:12.000000000Z", 1L, "sub-epoch-1", null, false);
        DeviceSignalIngestResult endRb = manager.ingest(rolledBackInactive);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, endRb.status());
        assertEquals("ENDED", endRb.eventStatus());
        assertEquals(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME, endRb.diagnosticCode());
        EventRow endedEvent = store.findEventById(act1.eventId()).orElseThrow();
        assertNull(endedEvent.endedAt());
        assertEquals("2026-12-25T10:00:10.000000000Z", endedEvent.lastObservedAt());
        EventSignalRow sigRow = store.findSignalByDedupKey(
            act1.sourceId(), codec.encodeOn1Seq("Changed", false, "p1-scope", "12").sha256Hex()).orElseThrow();
        assertEquals("2026-12-25T10:00:05.000000000Z", sigRow.occurredAt());

        // Exact replay of rolled-back INACTIVE before detail clear MUST return DUPLICATE (NOT DEDUP_FACT_CONFLICT)!
        DeviceSignalIngestResult endRbReplay = manager.ingest(rolledBackInactive);
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, endRbReplay.status());
        assertEquals(act1.eventId(), endRbReplay.eventId());
        assertEquals(2L, endRbReplay.eventRevision());
    }

    @Test
    @DisplayName("P1-2 / P2-4 / P2-6 — 跨 GAP 不同 sequence_scope 不可续接 UNKNOWN、续接 A 不回退新 SNAPSHOT 水位、同 scope 过时序号拒收")
    void p1DiffScopeCannotResumeUnknownP2Case2bWatermarkAndGapStaleSameScope() {
        List<NameValuePair> rule = List.of(new NameValuePair("Rule", "RuleP1Scope"));
        DeviceSignalIngestResult a = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "10", "scope-A", "2026-12-25T10:00:01Z", "2026-12-25T10:00:01.000000000Z",
            1L, "sub-epoch-1", "move-p1-2", false));
        String sourceId = a.sourceId();

        manager.recordGap(DeviceSignalGapControl.builder()
            .siteId(SITE_ID).protocol(DeviceEventProtocolEnum.ONVIF)
            .deviceId(ONVIF_DEV).channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId()).channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .sourceId(sourceId).expectedCaptureEpoch(1L).subscriptionEpoch("sub-epoch-1")
            .gapReason(DeviceEventGapReasonEnum.OBSERVATION_GAP)
            .gapAt("2026-12-25T10:00:02.000000000Z").build());
        registry.setLease(sourceId, "sub-epoch-2", BASE_NOW.plusSeconds(3600));

        // P2-6: GAP -> LIVE stale same-scope sequence (seq 10 <= pre-gap 10) rejected on SNAPSHOT/ACTIVE/INACTIVE
        DeviceSignalIngestResult staleGapSnap = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.SNAPSHOT, false, "Initialized", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "10", "scope-A", "2026-12-25T10:00:03Z", "2026-12-25T10:00:03.000000000Z",
            2L, "sub-epoch-2", null, false));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, staleGapSnap.status());
        assertEquals(DeviceEventDiagnosticCode.UNORDERED_INPUT, staleGapSnap.diagnosticCode());

        // P1-2: Different sequence_scope ("scope-B") CANNOT resume UNKNOWN A even with crossGapResetSafeSequence=true!
        DeviceSignalIngestResult diffScopeEnd = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "99", "scope-B", "2026-12-25T10:00:04Z", "2026-12-25T10:00:04.000000000Z",
            2L, "sub-epoch-2", "move-p1-2", true));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, diffScopeEnd.status());
        assertEquals(DeviceEventDiagnosticCode.UNORDERED_INPUT, diffScopeEnd.diagnosticCode());
        assertEquals("UNKNOWN", store.findEventById(a.eventId()).orElseThrow().status());

        DeviceSignalIngestResult diffScopeResume = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "100", "scope-B", "2026-12-25T10:00:04Z", "2026-12-25T10:00:04.100000000Z",
            2L, "sub-epoch-2", "move-p1-2", true));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, diffScopeResume.status());
        assertEquals(DeviceEventDiagnosticCode.UNORDERED_INPUT, diffScopeResume.diagnosticCode());
        assertEquals("UNKNOWN", store.findEventById(a.eventId()).orElseThrow().status());

        // P2-6 & P2-4: New sequence_scope SNAPSHOT(false) after GAP IS accepted (E25), establishing a newer watermark (T=10:00:09)...
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.SNAPSHOT, false, "Initialized", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "500", "scope-NEW", "2026-12-25T10:00:09Z", "2026-12-25T10:00:09.000000000Z",
            2L, "sub-epoch-2", null, false)).status());

        // ...then resuming A with matching scope-A seq=11 and earlier T=10:00:05 resumes A to ACTIVE WITHOUT regressing source watermark!
        DeviceSignalIngestResult resumedA = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "11", "scope-A", "2026-12-25T10:00:05Z", "2026-12-25T10:00:10.000000000Z",
            2L, "sub-epoch-2", "move-p1-2", true));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, resumedA.status());
        assertEquals("ACTIVE", resumedA.eventStatus());
        EventSourceStateRow srcAfterResume = store.findSourceById(sourceId).orElseThrow();
        assertEquals(1, srcAfterResume.baselineActive());
        assertEquals("500", srcAfterResume.lastSequence(), "Case 2b resume must not regress newer post-gap SNAPSHOT watermark");
        assertEquals("scope-NEW", srcAfterResume.sequenceScope());
    }

    @Test
    @DisplayName("P1-3 — 指向已 ENDED correlation_key 的迟到 ACTIVE/INACTIVE 零写拒收，不得误关/劫持无关 ACTIVE B 或新建事件")
    void p1LateActiveAndInactiveForEndedCorrelationKeyRejectedWithZeroMutations() {
        List<NameValuePair> rule = List.of(new NameValuePair("Rule", "RuleP1Ended"));
        // 1. Create and end event A with correlation "move-ended"
        DeviceSignalIngestResult aStart = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "1", "s-end", "2026-12-25T10:00:01Z", "2026-12-25T10:00:01.000000000Z",
            1L, "sub-epoch-1", "move-ended", false));
        DeviceSignalIngestResult aEnd = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "2", "s-end", "2026-12-25T10:00:02Z", "2026-12-25T10:00:02.000000000Z",
            1L, "sub-epoch-1", "move-ended", false));
        assertEquals("ENDED", aEnd.eventStatus());
        String sourceId = aStart.sourceId();

        // 2. With NO active event: late ACTIVE & late INACTIVE with "move-ended" -> rejected, 0 DB mutations!
        int sigCountNoActive = jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal WHERE source_id = ?", Integer.class, sourceId);
        int evtCountNoActive = jdbc.queryForObject("SELECT COUNT(*) FROM tb_event WHERE source_id = ?", Integer.class, sourceId);

        DeviceSignalIngestResult lateActiveNoB = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "3", "s-end", "2026-12-25T10:00:03Z", "2026-12-25T10:00:03.000000000Z",
            1L, "sub-epoch-1", "move-ended", false));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, lateActiveNoB.status());
        assertEquals(DeviceEventDiagnosticCode.UNORDERED_INPUT, lateActiveNoB.diagnosticCode());

        DeviceSignalIngestResult lateInactiveNoB = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "4", "s-end", "2026-12-25T10:00:04Z", "2026-12-25T10:00:04.000000000Z",
            1L, "sub-epoch-1", "move-ended", false));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, lateInactiveNoB.status());
        assertEquals(DeviceEventDiagnosticCode.UNMATCHED_RECOVERY, lateInactiveNoB.diagnosticCode());
        assertEquals(sigCountNoActive, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal WHERE source_id = ?", Integer.class, sourceId));
        assertEquals(evtCountNoActive, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event WHERE source_id = ?", Integer.class, sourceId));

        // 3. Start unrelated ACTIVE event B (WITHOUT correlation_key, to prove B cannot be hijacked or closed!)
        DeviceSignalIngestResult bStart = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "5", "s-end", "2026-12-25T10:00:05Z", "2026-12-25T10:00:05.000000000Z",
            1L, "sub-epoch-1", null, false));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, bStart.status());
        String eventBId = bStart.eventId();
        int sigCountWithB = jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal WHERE source_id = ?", Integer.class, sourceId);

        // Late ACTIVE with A's ended correlation_key must NOT hijack B's correlation_key!
        DeviceSignalIngestResult lateActiveWithB = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "6", "s-end", "2026-12-25T10:00:06Z", "2026-12-25T10:00:06.000000000Z",
            1L, "sub-epoch-1", "move-ended", false));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, lateActiveWithB.status());
        assertEquals(DeviceEventDiagnosticCode.UNORDERED_INPUT, lateActiveWithB.diagnosticCode());

        // Late INACTIVE with A's ended correlation_key must NOT close unrelated ACTIVE B!
        DeviceSignalIngestResult lateInactiveWithB = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.INACTIVE, false, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "7", "s-end", "2026-12-25T10:00:07Z", "2026-12-25T10:00:07.000000000Z",
            1L, "sub-epoch-1", "move-ended", false));
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, lateInactiveWithB.status());
        assertEquals(DeviceEventDiagnosticCode.UNMATCHED_RECOVERY, lateInactiveWithB.diagnosticCode());

        EventRow rowB = store.findEventById(eventBId).orElseThrow();
        assertEquals("ACTIVE", rowB.status());
        assertEquals(1L, rowB.revision());
        assertNull(rowB.correlationKey(), "Unrelated ACTIVE event B must not have its correlation_key hijacked");
        assertEquals(sigCountWithB, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal WHERE source_id = ?", Integer.class, sourceId));
    }

    @Test
    @DisplayName("P2-5 / P2-8c — 非 id1 策略校验 sourceNotificationId/Scope；Gap 校验 subscriptionEpoch 与新活跃租约防呆")
    void p2NotificationIdAppGateAndGapSubscriptionEpochValidation() {
        // P2-5: NUL / blank / >256 in sourceNotificationId or >128 in sourceNotificationScope rejected even under GB1!
        DeviceSignal badNotifId = DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.GB28181)
            .siteId(SITE_ID).deviceId(GB_DEV).channelId(GB_CH)
            .registrationId(gbChannelReg.registrationId()).channelRegistrationId(gbChannelReg.channelRegistrationId())
            .authVersion(gbChannelReg.authVersion())
            .originalType(DeviceEventCanonicalCodec.GB_ORIGINAL_TYPE)
            .signalType(DeviceSignalTypeEnum.TRIGGER).active(null)
            .dedupStrategy(DeviceEventDedupStrategyEnum.GB1)
            .sourceNotificationId("bad\0id")
            .captureEpoch(1L).receivedAt("2026-12-25T10:00:00.000000000Z")
            .rawOccurredAt("2026-12-25T18:00:00")
            .topicLocalPath(DeviceEventCanonicalCodec.GB_TOPIC_LOCAL_PATH)
            .gbPacketDeviceId(GB_CH).gbSn("9901").gbAlarmMethod("5").gbAlarmType("2")
            .build();
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, manager.ingest(badNotifId).status());

        DeviceSignal overScope = DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.GB28181)
            .siteId(SITE_ID).deviceId(GB_DEV).channelId(GB_CH)
            .registrationId(gbChannelReg.registrationId()).channelRegistrationId(gbChannelReg.channelRegistrationId())
            .authVersion(gbChannelReg.authVersion())
            .originalType(DeviceEventCanonicalCodec.GB_ORIGINAL_TYPE)
            .signalType(DeviceSignalTypeEnum.TRIGGER).active(null)
            .dedupStrategy(DeviceEventDedupStrategyEnum.GB1)
            .sourceNotificationScope("s".repeat(129))
            .captureEpoch(1L).receivedAt("2026-12-25T10:00:00.000000000Z")
            .rawOccurredAt("2026-12-25T18:00:00")
            .topicLocalPath(DeviceEventCanonicalCodec.GB_TOPIC_LOCAL_PATH)
            .gbPacketDeviceId(GB_CH).gbSn("9902").gbAlarmMethod("5").gbAlarmType("2")
            .build();
        DeviceSignalIngestResult overScopeRes = manager.ingest(overScope);
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, overScopeRes.status());
        assertEquals(DeviceEventDiagnosticCode.OVERSIZE, overScopeRes.diagnosticCode());

        // P2-8c: Gap control validates subscriptionEpoch (NUL/oversize) and rejects stale subscriptionEpoch when newer active lease exists!
        List<NameValuePair> rule = List.of(new NameValuePair("Rule", "RuleP2GapSub"));
        DeviceSignalIngestResult act = manager.ingest(onvifSignal(
            DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, "IsMotion", rule,
            DeviceSignalTypeEnum.ACTIVE, true, "Changed", DeviceEventDedupStrategyEnum.ON1_SEQ,
            "1", "s-gap", "2026-12-25T10:00:01Z", "2026-12-25T10:00:01.000000000Z",
            1L, "sub-epoch-1", null, false));
        registry.setLease(act.sourceId(), "sub-epoch-newer", BASE_NOW.plusSeconds(3600));

        DeviceSignalGapControl badSubGap = DeviceSignalGapControl.builder()
            .siteId(SITE_ID).protocol(DeviceEventProtocolEnum.ONVIF)
            .deviceId(ONVIF_DEV).channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId()).channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .sourceId(act.sourceId()).expectedCaptureEpoch(1L)
            .subscriptionEpoch("bad\0epoch")
            .gapReason(DeviceEventGapReasonEnum.SUBSCRIPTION_LOST)
            .gapAt("2026-12-25T10:00:02.000000000Z").build();
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, manager.recordGap(badSubGap).status());

        DeviceSignalGapControl staleSubGap = DeviceSignalGapControl.builder()
            .siteId(SITE_ID).protocol(DeviceEventProtocolEnum.ONVIF)
            .deviceId(ONVIF_DEV).channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId()).channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .sourceId(act.sourceId()).expectedCaptureEpoch(1L)
            .subscriptionEpoch("sub-epoch-1")
            .gapReason(DeviceEventGapReasonEnum.SUBSCRIPTION_LOST)
            .gapAt("2026-12-25T10:00:02.000000000Z").build();
        DeviceSignalIngestResult staleSubRes = manager.recordGap(staleSubGap);
        assertEquals(DeviceSignalIngestResult.Status.REJECTED, staleSubRes.status());
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, staleSubRes.diagnosticCode());
        assertEquals("ACTIVE", store.findEventById(act.eventId()).orElseThrow().status());
    }

    // -------------------------------------------------------------------------
    // Signal builders
    // -------------------------------------------------------------------------

    private DeviceSignal gbSignal(ResolvedEventSource reg, String sn, String rawAlarmTime, String receivedAt) {
        return gbSignalBuilder(reg, sn, rawAlarmTime, receivedAt).build();
    }

    private DeviceSignal.Builder gbSignalBuilder(ResolvedEventSource reg, String sn, String rawAlarmTime, String receivedAt) {
        return DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.GB28181)
            .siteId(reg.siteId())
            .deviceId(reg.deviceId())
            .channelId(reg.channelId())
            .registrationId(reg.registrationId())
            .channelRegistrationId(reg.channelRegistrationId())
            .authVersion(reg.authVersion())
            .deviceName("国标设备")
            .channelName(reg.channelId() == null ? null : "国标通道")
            .originalType(DeviceEventCanonicalCodec.GB_ORIGINAL_TYPE)
            .signalType(DeviceSignalTypeEnum.TRIGGER)
            .active(null)
            .dedupStrategy(DeviceEventDedupStrategyEnum.GB1)
            .captureEpoch(1L)
            .receivedAt(receivedAt)
            .rawOccurredAt(rawAlarmTime)
            .topicLocalPath(DeviceEventCanonicalCodec.GB_TOPIC_LOCAL_PATH)
            .gbPacketDeviceId(reg.channelId() != null ? reg.channelId() : reg.deviceId())
            .gbSn(sn)
            .gbAlarmMethod("5")
            .gbAlarmType("2")
            .sourceLevel("1");
    }

    private DeviceSignal onvifSignal(String topicLocalPath,
                                     String propertyName,
                                     List<NameValuePair> sources,
                                     DeviceSignalTypeEnum signalType,
                                     Boolean active,
                                     String propertyOperation,
                                     DeviceEventDedupStrategyEnum strategy,
                                     String seq,
                                     String seqScope,
                                     String rawOccurredAt,
                                     String receivedAt,
                                     long captureEpoch,
                                     String subscriptionEpoch,
                                     String sourceEventId,
                                     boolean crossGapResetSafe) {
        return DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.ONVIF)
            .siteId(SITE_ID)
            .deviceId(ONVIF_DEV)
            .channelId(ONVIF_CH)
            .registrationId(onvifChannelReg.registrationId())
            .channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .deviceName("门口摄像机")
            .channelName("主码流")
            .signalType(signalType)
            .active(active)
            .propertyOperation(propertyOperation)
            .dedupStrategy(strategy)
            .sourceSequence(seq)
            .sequenceScope(seqScope)
            .crossGapResetSafeSequence(crossGapResetSafe)
            .sourceEventId(sourceEventId)
            .correlationScope(sourceEventId == null ? null : "onvif-corr-scope")
            .captureEpoch(captureEpoch)
            .subscriptionEpoch(subscriptionEpoch)
            .receivedAt(receivedAt)
            .rawOccurredAt(rawOccurredAt)
            .topicNamespaceUri(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE)
            .topicLocalPath(topicLocalPath)
            .stableSources(sources)
            .propertyName(propertyName)
            .diagnosticAttributes(List.of(new NameValuePair("Zone", "DynamicZone-1")))
            .build();
    }
}
