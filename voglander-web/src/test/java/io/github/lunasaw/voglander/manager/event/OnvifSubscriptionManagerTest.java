package io.github.lunasaw.voglander.manager.event;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalGapControl;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult.Status;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit.State;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionWrite;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ScopeMode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventSubscriptionLeaseStore;

/** Separate datasource, transaction manager, registration registry and process ID for every simulated node. */
class OnvifSubscriptionManagerTest {
    private static final Instant START = Instant.parse("2026-12-26T08:00:00Z");
    private static final Duration TTL = Duration.ofSeconds(30);
    private static final String POLICY = "a".repeat(64);
    private static final String CAMERA = "onvif-entrance";
    private final AtomicReference<Instant> databaseTime = new AtomicReference<>(START);
    private final AtomicInteger published = new AtomicInteger();
    private String url;
    private Node first;
    private Node second;
    private ResolvedEventSource device;

    private record Node(JdbcTemplate db, DeviceEventStore events, EventRegistrationIdentityManager registry,
                        EventSubscriptionLeaseStore leases, DeviceEventManager writer, OnvifSubscriptionManager owner) {}

    @BeforeEach
    void initialize(@TempDir Path dir) {
        url = "jdbc:sqlite:" + dir.resolve("lease.db") + "?busy_timeout=10000&foreign_keys=on";
        SqliteSchemaInitializer schema = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(schema, "dataSource", new DriverManagerDataSource(url));
        schema.initSchemaIfEmpty();
        first = node();
        second = node();
        device = first.registry.syncDeviceRegistration("ONVIF", CAMERA, "endpoint", ZoneOffset.UTC);
    }

    private Node node() {
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        var store = new DeviceEventStore(db);
        var props = new EventPlatformProperties();
        props.setSiteId("site");
        Clock local = Clock.fixed(START, ZoneOffset.UTC);
        var leases = new EventSubscriptionLeaseStore(db, databaseTime::get);
        var registry = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(db), props, local, leases);
        var codec = new DeviceEventCanonicalCodec();
        var writer = new DeviceEventManager(store, registry, new DeviceEventStateMachine(codec), codec,
            new DeviceEventClockValidator(), new DeviceEventDiagnostics(), event -> published.incrementAndGet(),
            local, 3, 1L, ignored -> {});
        return new Node(db, store, registry, leases, writer, new OnvifSubscriptionManager(store, leases, registry, writer));
    }

    private SubscriptionPermit active(Node node) {
        var token = node.owner.claim(device, POLICY, TTL).orElseThrow();
        assertEquals(State.GAPPING, token.state());
        assertTrue(node.owner.activate(token, 1, TTL).isEmpty());
        var starting = node.owner.advance(token, 8, true).orElseThrow();
        assertEquals(State.STARTING, starting.state());
        assertTrue(node.owner.activate(starting, 0, TTL).isEmpty());
        return node.owner.activate(starting, 1, TTL).orElseThrow();
    }

    private DeviceSignal signal(ResolvedEventSource src, String key, long capture, String epoch) {
        return DeviceSignal.builder().protocol(DeviceEventProtocolEnum.ONVIF)
            .siteId(src.siteId()).registrationId(src.registrationId()).deviceId(src.deviceId())
            .channelId(src.channelId()).channelRegistrationId(src.channelRegistrationId())
            .authVersion(src.authVersion()).deviceName("entrance")
            .channelName(src.channelId() == null ? null : "channel")
            .signalType(DeviceSignalTypeEnum.ACTIVE).active(true).propertyOperation("Changed")
            .dedupStrategy(DeviceEventDedupStrategyEnum.ON1_SEQ)
            .sourceSequence(Long.toString(capture)).sequenceScope("camera")
            .captureEpoch(capture).subscriptionEpoch(epoch)
            .receivedAt(EventUtcTimestamps.format(databaseTime.get())).rawOccurredAt(databaseTime.get().toString())
            .topicNamespaceUri(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE)
            .topicLocalPath(DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION)
            .stableSources(List.of(new NameValuePair("Rule", key))).propertyName("IsMotion").build();
    }

    private DeviceSignalIngestResult ingest(Node node, SubscriptionPermit token, String key, long capture) {
        return node.writer.ingestSubscribed(signal(device, key, capture, token.epoch()), token, () -> true);
    }

    private int count(String table) {
        return first.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void stale(DeviceSignalIngestResult result) {
        assertEquals(Status.REJECTED, result.status(), result.reason());
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, result.diagnosticCode());
    }

    @Test
    void databaseClockAndOnlyOneIndependentNodeWinsEvenOnTheFirstInsert() throws Exception {
        Instant before = Instant.now().minusSeconds(2);
        var dbInstant = new EventSubscriptionLeaseStore(first.db).databaseNow();
        assertTrue(dbInstant.isAfter(before) && dbInstant.isBefore(Instant.now().plusSeconds(2)));
        var ready = new CountDownLatch(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var claims = List.of(first, second).stream().map(n -> pool.submit(() -> {
                ready.countDown();
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                return n.owner.claim(device, POLICY, TTL);
            })).toList();
            int wins = 0;
            for (var claim : claims) {
                if (claim.get(15, TimeUnit.SECONDS).isPresent()) {
                    wins++;
                }
            }
            assertEquals(1, wins);
            assertEquals(1, count("tb_event_subscription_lease"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void forwardedPermitLatestVersionExactKeysAndTopicCapabilityAreAllRequired() {
        var token = active(first);
        assertTrue(second.owner.renew(token, TTL).isEmpty());
        assertTrue(second.owner.interrupt(token, DeviceEventGapReasonEnum.OFFLINE).isEmpty());
        stale(ingest(second, token, "one", 1));
        stale(first.writer.ingest(signal(device, "one", 1, token.epoch())));
        stale(ingest(first, token, "one", 2));
        assertEquals(0, count("tb_event_source_state"));
        var created = ingest(first, token, "one", 1);
        assertEquals(Status.ACCEPTED, created.status(), created.reason());
        assertEquals(Status.DUPLICATE, ingest(first, token, "one", 1).status());
        var row = first.events.findSourceById(created.sourceId()).orElseThrow();
        assertEquals(token.epoch(), first.registry.currentSubscription(created.sourceId()).orElseThrow().subscriptionEpoch());
        assertTrue(second.registry.currentSubscription(row.sourceFingerprint()).isEmpty());
        assertTrue(first.registry.currentSubscription("wildcard").isEmpty());
        first.events.executeInNewWriteTransaction(() -> {
            var altered = new SubscriptionWrite.StoredSource(row.sourceId(), "b".repeat(64));
            var exact = new SubscriptionWrite.StoredSource(row.sourceId(), row.sourceFingerprint());
            assertTrue(first.registry.authorizeSubscription(new SubscriptionWrite(token, device, altered,
                DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, null, START)).isEmpty());
            assertTrue(first.registry.authorizeSubscription(new SubscriptionWrite(token, device, exact,
                DeviceEventCanonicalCodec.ONVIF_TOPIC_VIDEO_SOURCE_MOTION, null, START)).isEmpty());
            assertTrue(first.registry.authorizeSubscription(new SubscriptionWrite(token, device, exact,
                DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION, null, START)).isPresent());
            return null;
        });
        var renewed = first.owner.renew(token, TTL).orElseThrow();
        assertEquals(token.version() + 1, renewed.version());
        stale(ingest(first, token, "one", 1));
        assertEquals(Status.DUPLICATE, ingest(first, renewed, "one", 1).status());
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, published.get());
    }

    @Test
    void expiryBetweenWritesAndCommitRollsBackEveryRowAndSuppressesPublication() {
        var token = active(first);
        AtomicInteger checks = new AtomicInteger();
        var result = first.writer.ingestSubscribed(signal(device, "one", 1, token.epoch()), token, () -> {
            if (checks.incrementAndGet() == 2) {
                assertEquals(1, count("tb_event_signal"));
                databaseTime.set(token.expiresAt());
            }
            return true;
        });
        stale(result);
        assertEquals(2, checks.get());
        for (String table : List.of("tb_event_source_state", "tb_event", "tb_event_signal")) {
            assertEquals(0, count(table));
        }
        assertEquals(0, published.get());
        assertTrue(first.owner.renew(token, TTL).isEmpty());
        assertTrue(first.owner.interrupt(token, DeviceEventGapReasonEnum.OFFLINE).isEmpty());
    }

    private SubscriptionPermit storedLease() {
        return first.leases.lock(device.siteId(), device.registrationId()).orElseThrow();
    }

    @Test
    void renewalCannotUpdateTheRowAtThePreviousDeadline() {
        var held = active(first);
        databaseTime.set(held.expiresAt().minusSeconds(1));
        var updated = new AtomicBoolean();
        var leases = new EventSubscriptionLeaseStore(first.db, databaseTime::get) {
            @Override
            public boolean replace(SubscriptionPermit expected, SubscriptionPermit next, Instant now) {
                assertEquals(held, expected);
                assertEquals(held.expiresAt().minusSeconds(1), now);
                databaseTime.set(held.expiresAt());
                updated.set(super.replace(expected, next, now));
                return updated.get();
            }
        };
        var delayed = new OnvifSubscriptionManager(first.events, leases, first.registry, first.writer);
        var result = delayed.renew(held, Duration.ofSeconds(45));
        assertEquals(held.expiresAt(), databaseTime.get());
        assertAll(() -> assertEquals(Optional.empty(), result),
            () -> assertFalse(updated.get()), () -> assertEquals(held, storedLease()));
        assertEquals(held.generation() + 1, active(second).generation());
    }

    private OnvifSubscriptionManager beforeCommit(Runnable delay) {
        var store = new DeviceEventStore(first.db) {
            @Override
            public <T> T executeInNewWriteTransaction(Supplier<T> work) {
                return super.executeInNewWriteTransaction(() -> {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void beforeCommit(boolean readOnly) {
                            delay.run();
                        }
                    });
                    return work.get();
                });
            }
        };
        return new OnvifSubscriptionManager(store, first.leases, first.registry, first.writer);
    }

    private OnvifSubscriptionManager expireAtCommit(SubscriptionPermit held, State state, Instant deadline) {
        databaseTime.set(deadline.minusSeconds(1));
        return beforeCommit(() -> {
            var written = storedLease();
            assertEquals(held.version() + 1, written.version());
            assertEquals(state, written.state());
            databaseTime.set(deadline);
        });
    }

    @Test
    void renewalCannotReviveAnOwnerExpiringBeforeCommit() {
        var held = active(first);
        var delayed = expireAtCommit(held, State.ACTIVE, held.expiresAt());
        var result = delayed.renew(held, Duration.ofSeconds(45));
        assertEquals(held.expiresAt(), databaseTime.get());
        assertTrue(result.isEmpty());
        assertEquals(held, storedLease());
        stale(ingest(first, held, "one", 1));
        var next = active(second);
        assertEquals(held.generation() + 1, next.generation());
        assertTrue(first.owner.renew(held, TTL).isEmpty());
        assertTrue(first.owner.interrupt(held, DeviceEventGapReasonEnum.OFFLINE).isEmpty());
        assertEquals(next, storedLease());
        stale(ingest(first, held, "one", 1));
        for (String table : List.of("tb_event_source_state", "tb_event", "tb_event_signal")) {
            assertEquals(0, count(table));
        }
        assertEquals(0, published.get());
        assertEquals(Status.ACCEPTED, ingest(second, next, "one", 1).status());
        assertEquals(1, published.get());
    }

    @Test
    void renewalCannotReturnAnAlreadyExpiredShorterLease() {
        var held = active(first);
        var delayed = expireAtCommit(held, State.ACTIVE, START.plusSeconds(1));
        assertTrue(delayed.renew(held, Duration.ofSeconds(1)).isEmpty());
        assertEquals(held, storedLease());
        assertTrue(first.owner.current(held));
        assertTrue(second.owner.claim(device, POLICY, TTL).isEmpty());
    }

    @Test
    void activationCannotExtendAStartingLeaseAcrossItsDeadline() {
        var token = first.owner.claim(device, POLICY, TTL).orElseThrow();
        var starting = first.owner.advance(token, 1, true).orElseThrow();
        var delayed = expireAtCommit(starting, State.ACTIVE, starting.expiresAt());
        assertTrue(delayed.activate(starting, 1, TTL).isEmpty());
        assertEquals(starting, storedLease());
        assertEquals(starting.generation() + 1, active(second).generation());
    }

    @Test
    void interruptionCannotOverrideTheTakeoverReasonAfterExpiry() {
        var held = active(first);
        var delayed = expireAtCommit(held, State.GAPPING, held.expiresAt());
        assertTrue(delayed.interrupt(held, DeviceEventGapReasonEnum.OFFLINE).isEmpty());
        assertEquals(held, storedLease());
        var takeover = second.owner.claim(device, POLICY, TTL).orElseThrow();
        assertEquals(DeviceEventGapReasonEnum.SUBSCRIPTION_LOST, takeover.gapReason());
    }

    @Test
    void expiredGapOwnerCannotStartOrReleaseAtCommit() {
        for (boolean start : List.of(true, false)) {
            var held = first.owner.claim(device, POLICY, TTL).orElseThrow();
            var delayed = expireAtCommit(held, start ? State.STARTING : State.RELEASED, held.expiresAt());
            assertTrue(delayed.advance(held, 1, start).isEmpty());
            assertEquals(held, storedLease());
        }
        assertEquals(1, second.owner.recoverExpired(1, 1, TTL));
    }

    @Test
    void claimExpiringAtCommitLeavesNoOwnerAndReportsStandby() {
        var delayed = beforeCommit(() -> databaseTime.set(storedLease().expiresAt()));
        var result = delayed.claimForCollection(device, POLICY, TTL);
        assertFalse(result.configurationMismatch());
        assertTrue(result.permit().isEmpty());
        assertEquals(0, count("tb_event_subscription_lease"));
        assertEquals(1, active(second).generation());
    }

    @Test
    void renewalPropagatesUnrelatedCommitFailures() {
        var held = active(first);
        var failure = new IllegalStateException("commit failed");
        var delayed = beforeCommit(() -> {
            assertEquals(held.version() + 1, storedLease().version());
            throw failure;
        });
        assertSame(failure, assertThrows(IllegalStateException.class, () -> delayed.renew(held, TTL)));
        assertEquals(held, storedLease());
    }

    @Test
    void expiredRecoveryAttemptLeavesThePreviousGenerationUntouched() {
        var old = active(second);
        databaseTime.set(old.expiresAt());
        var delayed = beforeCommit(() -> databaseTime.set(storedLease().expiresAt()));
        assertEquals(0, delayed.recoverExpired(1, 1, TTL));
        assertEquals(old, storedLease());
        assertEquals(1, first.owner.recoverExpired(1, 1, TTL));
        assertEquals(old.generation() + 1, storedLease().generation());
    }

    @Test
    void partialDrainCannotReportAStillHeldLeaseAtItsDeadline() {
        var active = active(first);
        assertEquals(Status.ACCEPTED, ingest(first, active, "one", 1).status());
        assertEquals(Status.ACCEPTED, ingest(first, active, "two", 1).status());
        var closing = first.owner.interrupt(active, DeviceEventGapReasonEnum.OFFLINE).orElseThrow();
        var delayed = beforeCommit(() -> databaseTime.set(closing.expiresAt()));
        assertTrue(delayed.advance(closing, 1, false).isEmpty());
        assertEquals(closing, storedLease());
        assertEquals(1, count("tb_event WHERE status='UNKNOWN'"));
        assertEquals(1, second.owner.recoverExpired(1, 1, TTL));
        assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
    }

    @Test
    void takeoverResumesAfterOneGapAndOldOwnerCannotCloseANewerActivation() {
        var old = active(first);
        var a = ingest(first, old, "one", 1);
        var b = ingest(first, old, "two", 1);
        assertEquals(Status.ACCEPTED, a.status());
        assertEquals(Status.ACCEPTED, b.status());
        assertTrue(second.owner.claim(device, POLICY, TTL).isEmpty());
        databaseTime.set(old.expiresAt());
        assertTrue(second.owner.claim(device, "c".repeat(64), TTL).isEmpty());
        var takeover = second.owner.claim(device, POLICY, TTL).orElseThrow();
        assertEquals(old.generation() + 1, takeover.generation());
        stale(ingest(first, old, "three", 1));
        stale(ingest(second, takeover, "three", 1));
        assertTrue(first.registry.currentSubscription(a.sourceId()).isEmpty());
        var partial = second.owner.advance(takeover, 1, true).orElseThrow();
        assertEquals(State.GAPPING, partial.state());
        assertEquals(1, count("tb_event WHERE status='UNKNOWN'"));
        databaseTime.set(partial.expiresAt());
        var restarted = node();
        var claimed = restarted.owner.claim(device, POLICY, TTL).orElseThrow();
        var starting = restarted.owner.advance(claimed, 8, true).orElseThrow();
        assertEquals(State.STARTING, starting.state());
        assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
        var scope = new AuthorizedScope(ScopeMode.ALL_IN_SITE, "site", Set.of(), Set.of(), Set.of(), Set.of());
        for (var observation : List.of(a, b)) {
            var event = restarted.writer.getAuthorizedEvent(observation.eventId(), scope).orElseThrow();
            assertNull(event.durationMs());
        }
        assertEquals(2, count("tb_event_source_state WHERE continuity='GAP' AND capture_epoch=2"));
        assertEquals(2, count("tb_event_signal"));
        var latest = restarted.owner.activate(starting, 1, TTL).orElseThrow();
        assertTrue(second.owner.advance(partial, 1, false).isEmpty());
        assertTrue(first.owner.renew(old, TTL).isEmpty());
        stale(ingest(restarted, latest, "one", 1));
        var next = ingest(restarted, latest, "one", 2);
        assertEquals(Status.ACCEPTED, next.status(), next.reason());
        assertNotEquals(a.eventId(), next.eventId());
        var gap = DeviceSignalGapControl.builder().siteId("site").registrationId(device.registrationId())
            .deviceId(CAMERA).authVersion(device.authVersion()).sourceId(a.sourceId()).expectedCaptureEpoch(2)
            .subscriptionEpoch(old.epoch()).gapReason(DeviceEventGapReasonEnum.OFFLINE)
            .gapAt(EventUtcTimestamps.format(databaseTime.get())).build();
        stale(first.writer.recordGapSubscribed(gap, old, () -> true));
        assertEquals("ACTIVE", first.events.findEventById(next.eventId()).orElseThrow().status());
        assertEquals(5, published.get());
    }

    @Test
    void deletionIsExactFencedAndCannotBeReplayedOnAReactivatedRule() {
        var old = active(first);
        var a = ingest(first, old, "one", 1);
        var b = ingest(first, old, "two", 1);
        var control = DeviceSignalGapControl.builder().siteId("site").registrationId(device.registrationId())
            .deviceId(CAMERA).authVersion(device.authVersion()).expectedCaptureEpoch(1L)
            .topicNamespaceUri(DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE)
            .topicLocalPath(DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION).propertyName("IsMotion")
            .stableSources(List.of(new NameValuePair("Rule", "one"))).subscriptionEpoch(old.epoch())
            .gapReason(DeviceEventGapReasonEnum.DELETED).gapAt(EventUtcTimestamps.format(databaseTime.get()));
        assertEquals(Status.REJECTED, first.writer.recordGapSubscribed(
            control.sourceId(b.sourceId()).build(), old, () -> true).status());
        assertEquals(2, count("tb_event WHERE status='ACTIVE'"));
        var exact = control.sourceId(null).build();
        var deleted = first.writer.recordGapSubscribed(exact, old, () -> true);
        assertEquals(Status.ACCEPTED, deleted.status(), deleted.reason());
        assertEquals("UNKNOWN", first.events.findEventById(a.eventId()).orElseThrow().status());
        assertEquals("ACTIVE", first.events.findEventById(b.eventId()).orElseThrow().status());
        assertEquals(2, count("tb_event_signal"));
        assertFalse(first.owner.current(old));
        var next = first.leases.lock(device.siteId(), device.registrationId()).orElseThrow();
        assertEquals(old.generation() + 1, next.generation());
        assertEquals(old.version() + 1, next.version());
        assertEquals(State.ACTIVE, next.state());
        assertEquals(old.topicMask(), next.topicMask());
        stale(ingest(first, old, "one", 2));
        databaseTime.set(START.plusSeconds(1));
        assertEquals(Status.ACCEPTED, ingest(first, next, "one", 2).status());
        stale(first.writer.recordGapSubscribed(exact, old, () -> true));
        assertEquals(2, count("tb_event WHERE status='ACTIVE'"));
        assertEquals(3, count("tb_event_signal"));
    }

    @Test
    void expiredNodeMayNotReturnPartialProgressEvenWhenLiveRowsRemain() {
        var held = active(first);
        ingest(first, held, "one", 1);
        var closing = first.owner.interrupt(held, DeviceEventGapReasonEnum.OFFLINE).orElseThrow();
        databaseTime.set(closing.expiresAt());
        assertTrue(first.owner.advance(closing, 4, false).isEmpty());
        assertEquals(1, count("tb_event WHERE status='ACTIVE'"));
    }

    @Test
    void offlineCleanupFencesChildrenAndCrashRecoveryCanDrainRetiredRegistrations() {
        var child = first.registry.syncChannelRegistration("ONVIF", CAMERA, "input", "child");
        var lease = active(first);
        var observed = first.writer.ingestSubscribed(signal(child, "ch", 1, lease.epoch()), lease, () -> true);
        assertEquals(Status.ACCEPTED, observed.status(), observed.reason());
        assertTrue(first.registry.currentSubscription(observed.sourceId()).isPresent());
        first.registry.markDeviceDeleted("ONVIF", CAMERA);
        assertTrue(first.registry.currentSubscription(observed.sourceId()).isEmpty());
        assertTrue(first.owner.renew(lease, TTL).isEmpty());
        assertEquals(0, second.owner.recoverExpired(5, 2, TTL));
        databaseTime.set(lease.expiresAt());
        assertEquals(1, second.owner.recoverExpired(5, 2, TTL));
        assertEquals(0, second.owner.recoverExpired(5, 2, TTL));
        assertEquals("UNKNOWN", second.events.findEventById(observed.eventId()).orElseThrow().status());
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        assertTrue(second.owner.claim(device, POLICY, TTL).isEmpty());
        assertEquals(1, count("tb_event_signal"));
    }

    @Test
    void explicitOfflineReleaseRequiresCompleteDrainAndRetainsEpochAndHistory() {
        var token = active(first);
        ingest(first, token, "one", 1);
        var closing = first.owner.interrupt(token, DeviceEventGapReasonEnum.OFFLINE).orElseThrow();
        assertTrue(first.owner.renew(token, TTL).isEmpty());
        stale(ingest(first, token, "two", 1));
        var released = first.owner.advance(closing, 1, false).orElseThrow();
        assertEquals(State.RELEASED, released.state());
        assertEquals(1, count("tb_event_source_state WHERE gap_reason='OFFLINE' AND capture_epoch=2"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(0, first.owner.recoverExpired(4, 8, TTL));
        assertTrue(second.owner.claim(device, "c".repeat(64), TTL).isEmpty());
        var restarted = second.owner.claim(device, POLICY, TTL).orElseThrow();
        assertEquals(token.generation() + 1, restarted.generation());
    }
}
