package io.github.lunasaw.voglander.service.event;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult.Status;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventRetentionManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Channel;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Notice;

class OnvifContinuityTest extends OnvifCollectionFixture {

    private <T> List<T> race(Callable<T> operation) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var barrier = new CyclicBarrier(2);
            Callable<T> simultaneous = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return operation.call();
            };
            var first = pool.submit(simultaneous);
            var second = pool.submit(simultaneous);
            return List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private DeviceSignalIngestResult once(Notice notice, long revision, String state) throws Exception {
        var pair = race(() -> send(notice));
        assertEquals(1, pair.stream().filter(r -> r.status() == Status.DUPLICATE).count(), pair.toString());
        var result = pair.stream().filter(r -> r.status() == Status.ACCEPTED).findFirst().orElseThrow();
        assertEquals(revision, result.eventRevision());
        assertEquals(state, result.eventStatus());
        assertEquals(pair.get(0).eventId(), pair.get(1).eventId());
        assertEquals(pair.get(0).eventRevision(), pair.get(1).eventRevision());
        assertEquals(revision, events.findEventById(result.eventId()).orElseThrow().revision());
        assertEquals(1, db.queryForObject("""
            SELECT count(*) FROM tb_event_signal WHERE source_id=? AND event_id=? AND event_revision=? AND outcome=?
            """, Integer.class, result.sourceId(), result.eventId(), revision, revision == 1 ? "CREATED" : "UPDATED"));
        assertEquals("ACTIVE".equals(state) ? 1 : 0, count("tb_event WHERE status='ACTIVE'"));
        return result;
    }

    @Test
    void concurrentCreationUpdatesAndRecoveryOnlyPublishCommittedTransitions() throws Exception {
        start();
        var first = once(change("1", "true", "A"), 1, "ACTIVE");
        assertEquals(first.eventId(), once(change("2", "true", "A"), 2, "ACTIVE").eventId());
        assertEquals(first.eventId(), once(change("3", "false", "A"), 3, "ENDED").eventId());
        var closed = events.findEventById(first.eventId()).orElseThrow();
        assertNotEquals(first.eventId(), once(change("4", "true", "B"), 1, "ACTIVE").eventId());
        assertEquals(closed, events.findEventById(first.eventId()).orElseThrow());
        assertEquals(1, count("tb_event_source_state"));
        assertEquals(2, count("tb_event"));
        assertEquals(4, count("tb_event_signal"));
        assertEquals(4, published.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void distinctConcurrentActivationsKeepOneSlotAndOneHistoryPerMovement(boolean sameMovement) throws Exception {
        start();
        record Attempt(String sequence, String movement, DeviceSignalIngestResult result) {}
        var next = new AtomicInteger();
        var pair = race(() -> {
            String sequence = Integer.toString(next.incrementAndGet());
            String movement = sameMovement || "1".equals(sequence) ? "A" : "B";
            return new Attempt(sequence, movement, send(change(sequence, "true", movement)));
        });
        var first = pair.stream().filter(a -> a.result().status() == Status.ACCEPTED
            && a.result().eventRevision() == 1).findFirst().orElseThrow();
        int expected = sameMovement && "1".equals(first.sequence()) ? 2 : 1;
        for (var attempt : pair) {
            var result = attempt.result();
            if (attempt == first || expected == 2) {
                assertEquals(Status.ACCEPTED, result.status(), result.reason());
                assertEquals(first.result().eventId(), result.eventId());
            } else {
                assertEquals(Status.REJECTED, result.status(), result.reason());
                assertEquals(sameMovement ? DeviceEventDiagnosticCode.UNORDERED_INPUT :
                    DeviceEventDiagnosticCode.MULTIPLE_ACTIVE, result.diagnosticCode());
            }
        }
        assertEquals(1, count("tb_event_source_state"));
        assertEquals(1, count("tb_event WHERE status='ACTIVE' AND active_slot=1"));
        assertEquals(1, count("tb_event_signal WHERE outcome='CREATED'"));
        assertEquals(expected, count("tb_event_signal"));
        assertEquals(expected, published.size());
        String id = first.result().eventId();
        var ended = send(change("3", "false", first.movement()));
        assertEquals(Status.ACCEPTED, ended.status(), ended.reason());
        assertEquals(id, ended.eventId());
        assertEquals(expected + 1L, ended.eventRevision());
        var terminal = events.findEventById(id).orElseThrow();
        var fresh = send(change("4", "true", "C"));
        assertEquals(Status.ACCEPTED, fresh.status(), fresh.reason());
        assertNotEquals(id, fresh.eventId());
        assertEquals(1L, fresh.eventRevision());
        assertEquals(terminal, events.findEventById(id).orElseThrow());
        assertEquals(1, count("tb_event WHERE status='ENDED' AND active_slot IS NULL"));
        assertEquals(1, count("tb_event WHERE status='ACTIVE' AND active_slot=1"));
        assertEquals(expected + 2, count("tb_event_signal"));
        assertEquals(expected + 2, published.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"A/1", "A/0", "B/1", "B/0", "A/snapshot", "B/snapshot"})
    void identityRejectionPrecedesSequenceRejectionWhenAnActivationWinsTheRace(String scenario) {
        start();
        var winner = send(change("2", "1", "B"));
        assertEquals(Status.ACCEPTED, winner.status());
        var event = events.findEventById(winner.eventId()).orElseThrow();
        var source = events.findSourceById(winner.sourceId()).orElseThrow();
        var sequences = db.queryForList("SELECT * FROM tb_event_subscription_sequence");
        String movement = scenario.substring(0, 1);
        String value = scenario.substring(2);
        var attempt = value.equals("snapshot")
            ? cell("gate", START.plusSeconds(3).toString(), "Initialized", "1", "1", "seq-a", movement)
            : change("1", value, movement);
        var reason = switch (scenario) {
            case "A/1" -> DeviceEventDiagnosticCode.MULTIPLE_ACTIVE;
            case "A/0" -> DeviceEventDiagnosticCode.UNMATCHED_RECOVERY;
            default -> DeviceEventDiagnosticCode.UNORDERED_INPUT;
        };
        rejected(reason, attempt);
        assertEquals(event, events.findEventById(winner.eventId()).orElseThrow());
        assertEquals(source, events.findSourceById(winner.sourceId()).orElseThrow());
        assertEquals(sequences, db.queryForList("SELECT * FROM tb_event_subscription_sequence"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, published.size());
        assertEquals("ENDED", send(change("3", "0", "B")).eventStatus());
        assertEquals(1, count("tb_event_subscription_sequence WHERE last_sequence='3'"));
    }

    @Test
    void losingTheEventVersionRollsBackTheSourceAndRetakesLocksInANewTransaction() {
        start();
        var first = send(change("1", "true", "A"));
        var original = events.findSourceById(first.sourceId()).orElseThrow();
        var before = events.findEventById(first.eventId()).orElseThrow();
        var traced = spy(events);
        var attempts = new ArrayList<Object>();
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            var holder = TransactionSynchronizationManager.getResource(db.getDataSource());
            assertNotNull(holder);
            attempts.add(holder);
            assertEquals(original, events.findSourceById(first.sourceId()).orElseThrow());
            assertEquals(before, events.findEventById(first.eventId()).orElseThrow());
            assertEquals(1, count("tb_event_signal"));
            assertEquals(1, published.size());
            return invocation.callRealMethod();
        }).when(traced).findSourceByFingerprintForUpdate(eq(original.siteId()), eq(original.sourceFingerprint()));
        doAnswer(invocation -> {
            assertEquals(2, events.findSourceById(first.sourceId()).orElseThrow().stateVersion());
            return attempts.size() == 1 ? 0 : invocation.callRealMethod();
        }).when(traced).updateEventConditional(eq(first.sourceId()), eq(first.eventId()), eq("ACTIVE"), eq(1L), any());
        var delays = new ArrayList<Long>();
        var retrying = new DeviceEventManager(traced, registry, new DeviceEventStateMachine(codec), codec, time, diagnostics,
            event -> published.add((DeviceEventCommittedAppEvent) event), local, 3, 10L, delay -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals(original, events.findSourceById(first.sourceId()).orElseThrow());
                delays.add(delay);
            });
        var adapter = new OnvifObservationService(gate, ownership, retrying, codec, time, diagnostics);
        var result = adapter.receive(target, permit, "camera", change("2", "true", "A"), now.get(), () -> true);
        assertEquals(Status.ACCEPTED, result.status(), result.reason());
        assertEquals(List.of(10L), delays);
        assertEquals(2, attempts.size());
        assertNotSame(attempts.get(0), attempts.get(1));
        var order = inOrder(traced);
        for (int i = 0; i < 2; i++) {
            order.verify(traced).findSourceByFingerprintForUpdate(original.siteId(), original.sourceFingerprint());
            order.verify(traced).findEventsByCorrelationKeyForUpdate(first.sourceId(), before.correlationKey());
            order.verify(traced).findActiveEventBySourceForUpdate(first.sourceId());
            order.verify(traced).updateSourceConditional(eq(first.sourceId()), eq(1L), eq(1L), eq("LIVE"), any());
            order.verify(traced).updateEventConditional(eq(first.sourceId()), eq(first.eventId()), eq("ACTIVE"), eq(1L), any());
        }
        order.verify(traced).insertSignal(any());
        verify(traced, times(1)).insertSignal(any());
        assertEquals(2, count("tb_event_signal"));
        assertEquals(2, events.findEventById(first.eventId()).orElseThrow().revision());
        assertEquals(2, published.size());
        assertEquals(2, published.get(1).revision());
    }

    @Test
    void twoCleanersAndExpiredOwnerRetainPermanentProofAndRequireCrossGapOrder() throws Exception {
        start();
        var old = permit;
        var first = send(change("1", "true", "A"));
        var retention = new DeviceEventRetentionManager(events);
        var cleared = race(() -> retention.clearSignalDetailsBatch(START.plusSeconds(3), START.plusSeconds(2), 8));
        assertEquals(1, cleared.stream().mapToInt(b -> b.cleared()).sum());
        var permanent = db.queryForMap("SELECT * FROM tb_event_signal");
        assertNotNull(permanent.get("detail_cleared_at"));
        assertNull(permanent.get("signal_type"));
        assertEquals(1, published.size());
        now.set(START.plusSeconds(61));
        connect();
        configure(target);
        start();
        assertEquals("UNKNOWN", events.findEventById(first.eventId()).orElseThrow().status());
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, observations.receive(target, old,
            "camera", change("2", "false", "A"), now.get(), () -> true).diagnosticCode());
        assertEquals(Status.DUPLICATE, send(change("1", "true", "A")).status());
        assertEquals(permanent, db.queryForMap("SELECT * FROM tb_event_signal"));
        assertEquals(2, published.size());
        assertEquals(Status.ACCEPTED, send(cell("gate", now.get().toString(), "Initialized",
            "1", "10", "seq-b", null)).status());
        var before = events.findEventById(first.eventId()).orElseThrow();
        send(cell("gate", now.get().toString(), "Changed", "0", "11", "seq-b", "A"));
        assertEquals(before, events.findEventById(first.eventId()).orElseThrow());
        var ended = send(change("2", "false", "A"));
        assertEquals("ENDED", ended.eventStatus(), ended.reason());
        assertEquals(first.eventId(), ended.eventId());
        assertEquals(3L, ended.eventRevision());
        assertEquals(3, published.size());
    }

    private Notice identified(Notice n, String id) {
        return append(n, pair("NotificationId", id), pair("NotificationScope", "device-notices"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"id1", "on1-seq", "on1-time"})
    void strategyIsFixedAcrossRestartAndMissingFieldsNeverSelectAFallback(String strategy) {
        configure(target(rule(strategy), null));
        start();
        var raw = change("1", "true", "A");
        var missing = switch (strategy) {
            case "id1" -> raw;
            case "on1-time" -> cell("gate", null, "Changed", "1", "1", "seq-a", "A");
            default -> cell("gate", START.toString(), "Changed", "1", null, null, "A");
        };
        assertEquals(Status.REJECTED, send(missing).status());
        assertEquals(0, count("tb_event_source_state"));
        var chosen = "id1".equals(strategy) ? identified(raw, "one") : raw;
        var result = send(chosen);
        assertEquals(Status.ACCEPTED, result.status(), result.reason());
        stop();
        connect();
        configure(target);
        start();
        assertEquals(Status.REJECTED, send(missing).status());
        assertEquals(Status.DUPLICATE, send(chosen).status());
        assertEquals(strategy, db.queryForObject("SELECT dedup_strategy FROM tb_event_source_state", String.class));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(2, published.size());
        stop();
        var other = target(rule("id1".equals(strategy) ? "on1-seq" : "id1"), null);
        assertTrue(ownership.claim(device, other.digest(codec), Duration.ofSeconds(60)).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Changed", "Initialized"})
    void lateTimeOnlyPropertyCannotRollBackTheBaselineOrReopenAfterAGap(String operation) {
        configure(target(rule("on1-time"), null));
        start();
        var recovery = send(cell("gate", START.plusSeconds(20).toString(), "Changed", "0", null, null, null));
        assertEquals(Status.ACCEPTED, recovery.status());
        stop();
        start();
        var before = events.findSourceById(recovery.sourceId()).orElseThrow();
        for (int second : new int[] {10, 20}) {
            rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                cell("gate", START.plusSeconds(second).toString(), operation, "1", null, null, null));
        }
        assertEquals(before, events.findSourceById(recovery.sourceId()).orElseThrow());
        assertEquals(0, count("tb_event"));
        assertEquals(1, count("tb_event_signal"));
        var fresh = send(cell("gate", START.plusSeconds(21).toString(), "Changed", "1", null, null, null));
        assertEquals("ACTIVE", fresh.eventStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Changed", "Initialized"})
    void aStableNotificationIdWithoutOrderMustNotInstallABaseline(String operation) {
        configure(target(rule("id1"), null));
        start();
        var missing = cell("gate", null, operation, "Changed".equals(operation) ? "0" : "1", null, null, null);
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, identified(missing, "no-order"));
        assertEquals(0, count("tb_event_source_state"));
        assertEquals(0, count("tb_event_signal"));
        assertEquals(0, published.size());
        assertEquals("ACTIVE", send(identified(change("1", "1", "A"), "yes-order")).eventStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveringTheSameMoveMustNotRegressTheSourcesPreGapSnapshot(boolean resume) {
        start();
        var active = send(change("1", "1", "A"));
        assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(100).toString(),
            "Initialized", "1", "100", "seq-a", null)).status());
        stop();
        start();
        var result = send(change("2", resume ? "1" : "0", "A"));
        assertEquals(Status.ACCEPTED, result.status(), result.reason());
        assertEquals(active.eventId(), result.eventId());
        assertEquals(resume ? "ACTIVE" : "ENDED", result.eventStatus());
        var source = events.findSourceById(active.sourceId()).orElseThrow();
        assertEquals("100", source.lastSequence());
        assertEquals("seq-a", source.sequenceScope());
        assertEquals(time.formatUtc30(START.plusSeconds(100)), source.lastOrderAt());
        assertEquals(resume ? 1 : 0, source.baselineActive());
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, change("3", "1", resume ? "A" : "B"));
        assertEquals(source, events.findSourceById(active.sourceId()).orElseThrow());
        assertEquals(1, count("tb_event"));
    }

    @Test
    void anUnidentifiedRecoveryCannotResolveTwoDifferentMovements() {
        start();
        var a = send(change("10", "1", "A"));
        stop();
        start();
        var b = send(cell("gate", START.plusSeconds(20).toString(), "Changed", "1", "1", "seq-b", "B"));
        assertEquals("ACTIVE", b.eventStatus());
        var before = events.findSourceById(a.sourceId()).orElseThrow();
        rejected(DeviceEventDiagnosticCode.UNMATCHED_RECOVERY, change("21", "0", null));
        assertEquals(before, events.findSourceById(a.sourceId()).orElseThrow());
        assertEquals("UNKNOWN", events.findEventById(a.eventId()).orElseThrow().status());
        assertEquals("ACTIVE", events.findEventById(b.eventId()).orElseThrow().status());
        assertEquals(2, count("tb_event_signal"));
        assertEquals(3, published.size());
        assertEquals("ENDED", send(change("22", "0", "A")).eventStatus());
        assertEquals("ACTIVE", events.findEventById(b.eventId()).orElseThrow().status());
        assertEquals("ENDED", send(cell("gate", START.plusSeconds(23).toString(),
            "Changed", "0", "2", "seq-b", "B")).eventStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void orderedDeletionRemainsTheLowerBoundAfterReconnection(boolean sequence) {
        configure(target(rule(sequence ? "on1-seq" : "on1-time"), null));
        start();
        String scope = sequence ? "seq-a" : null;
        var original = send(cell("gate", START.toString(), "Changed", "1", sequence ? "1" : null, scope, "A"));
        var deleted = cell("gate", START.plusSeconds(20).toString(), "Deleted", null, sequence ? "20" : null, scope, null);
        assertEquals("UNKNOWN", send(deleted).eventStatus());
        permit = permit.afterDeletion();
        assertEquals(Status.DUPLICATE, send(deleted).status());
        var source = events.findSourceById(original.sourceId()).orElseThrow();
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, cell("gate", START.plusSeconds(10).toString(),
            "Changed", "1", sequence ? "10" : null, scope, "B"));
        assertEquals(source, events.findSourceById(original.sourceId()).orElseThrow());
        assertEquals(1, count("tb_event_signal"));
        var next = send(cell("gate", START.plusSeconds(21).toString(), "Changed", "1", sequence ? "21" : null, scope, "B"));
        assertEquals("ACTIVE", next.eventStatus());
        assertNotEquals(original.eventId(), next.eventId());
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, deleted);
        assertEquals(1, count("tb_event WHERE status='UNKNOWN'"));
        assertEquals(1, count("tb_event WHERE status='ACTIVE'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"handoff", "handoff-clear", "handoff-restart", "live-false", "live-true",
        "live-restart", "live-id1", "different-scope", "different-scope-id1", "same-scope-clear"})
    void aDeletionStillOrdersReactivationAfterOwnershipOrSynchronization(String path) {
        boolean byId = path.endsWith("-id1");
        boolean handoff = path.startsWith("handoff");
        boolean switched = path.startsWith("different-scope");
        boolean sync = !handoff;
        configure(target(rule(byId ? "id1" : "on1-seq"), null));
        start();
        var first = send(byId ? identified(change("1", "1", "A"), "one") : change("1", "1", "A"));
        assertEquals(Status.ACCEPTED, first.status());
        if (handoff) {
            stop();
            start();
        }
        var removal = cell("gate", null, "Deleted", null, "7", "seq-a", null);
        assertEquals(Status.ACCEPTED, send(removal).status());
        if (!handoff) {
            permit = permit.afterDeletion();
        }
        if (sync) {
            var snapshot = cell("gate", START.plusSeconds(8).toString(), "Initialized",
                path.endsWith("true") ? "1" : "0", switched ? "1" : "8", switched ? "seq-b" : "seq-a", null);
            assertEquals(Status.ACCEPTED, send(byId ? identified(snapshot, "eight") : snapshot).status());
        }
        if (path.endsWith("clear")) {
            assertEquals(sync ? 2 : 1, new DeviceEventRetentionManager(events)
                .clearSignalDetailsBatch(START.plusSeconds(3), START.plusSeconds(2), 8).cleared());
        }
        if (path.endsWith("restart")) {
            stop();
            connect();
            configure(target);
            start();
        }
        var source = events.findSourceById(first.sourceId()).orElseThrow();
        var before = events.findEventById(first.eventId()).orElseThrow();
        assertEquals("UNKNOWN", before.status());
        assertEquals(2L, before.revision());
        var credentials = db.queryForList("SELECT * FROM tb_event_signal ORDER BY signal_id");
        for (var older : List.of("4", "7")) {
            var signal = change(older, "1", "A");
            rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, byId ? identified(signal, "old-" + older) : signal);
            assertEquals(source, events.findSourceById(first.sourceId()).orElseThrow());
            assertEquals(before, events.findEventById(first.eventId()).orElseThrow());
            assertEquals(credentials, db.queryForList("SELECT * FROM tb_event_signal ORDER BY signal_id"));
            assertEquals(2, published.size());
        }
        var next = change("9", "1", "A");
        var resumed = send(byId ? identified(next, "nine") : next);
        assertEquals(Status.ACCEPTED, resumed.status(), resumed.reason());
        assertEquals(first.eventId(), resumed.eventId());
        assertEquals("ACTIVE", resumed.eventStatus());
        assertEquals(3L, resumed.eventRevision());
        assertEquals(3, published.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "INACTIVE", "SNAPSHOT", "DELETED"})
    void anOlderSequenceCannotDriveAnotherScopeEvenWhenItsClockLooksNewer(String kind) {
        start();
        var a = send(change("1", "1", "A"));
        var deletion = cell("gate", START.plusSeconds(7).toString(), "Deleted", null, "7", "seq-a", null);
        assertEquals("UNKNOWN", send(deletion).eventStatus());
        permit = permit.afterDeletion();
        var b = send(cell("gate", START.plusSeconds(8).toString(), "Changed", "1", "1", "seq-b", "B"));
        assertEquals("ACTIVE", b.eventStatus());
        assertNotEquals(a.eventId(), b.eventId());
        var state = events.findSourceById(a.sourceId()).orElseThrow();
        var active = events.findEventById(b.eventId()).orElseThrow();
        var before = db.queryForList("SELECT * FROM tb_event_subscription_deletion");
        var at = START.plusSeconds(9).toString();
        var stale = switch (kind) {
            case "ACTIVE" -> cell("gate", at, "Changed", "1", "4", "seq-a", "B");
            case "INACTIVE" -> cell("gate", at, "Changed", "0", "4", "seq-a", "B");
            case "SNAPSHOT" -> cell("gate", at, "Initialized", "0", "4", "seq-a", null);
            case "DELETED" -> cell("gate", at, "Deleted", null, "4", "seq-a", null);
            default -> throw new IllegalArgumentException();
        };
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, stale);
        assertEquals(before, db.queryForList("SELECT * FROM tb_event_subscription_deletion"));
        assertEquals(state, events.findSourceById(a.sourceId()).orElseThrow());
        assertEquals(active, events.findEventById(b.eventId()).orElseThrow());
        assertEquals(2, count("tb_event_signal"));
        assertEquals(3, published.size());
        rejected(DeviceEventDiagnosticCode.MULTIPLE_ACTIVE, change("4", "1", "A"));
        var closed = send(change("4", "0", "A"));
        assertEquals(a.eventId(), closed.eventId());
        assertEquals("ENDED", closed.eventStatus());
        assertEquals(active, events.findEventById(b.eventId()).orElseThrow());
        assertEquals(1, events.findSourceById(b.sourceId()).orElseThrow().baselineActive());
        assertEquals("ENDED", send(cell("gate", START.plusSeconds(10).toString(),
            "Changed", "0", "2", "seq-b", "B")).eventStatus());
    }

    @Test
    void aSecondScopeRemovalMustNotEraseTheFirstEvenWhenTrimmedAndReopened() {
        start();
        var first = send(change("1", "1", "A"));
        assertEquals("UNKNOWN", send(cell("gate", START.plusSeconds(7).toString(),
            "Deleted", null, "7", "seq-a", null)).eventStatus());
        permit = permit.afterDeletion();
        assertEquals("ACTIVE", send(cell("gate", START.plusSeconds(8).toString(),
            "Changed", "1", "1", "seq-b", "B")).eventStatus());
        assertEquals("UNKNOWN", send(cell("gate", START.plusSeconds(9).toString(),
            "Deleted", null, "2", "seq-b", null)).eventStatus());
        permit = permit.afterDeletion();
        assertEquals(2, count("tb_event_subscription_deletion"));
        assertEquals(2, new DeviceEventRetentionManager(events)
            .clearSignalDetailsBatch(START.plusSeconds(3), START.plusSeconds(2), 8).cleared());
        stop();
        connect();
        configure(target);
        start();
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, cell("gate", START.plusSeconds(10).toString(),
            "Changed", "1", "4", "seq-a", "A"));
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, cell("gate", START.plusSeconds(10).toString(),
            "Deleted", null, "6", "seq-a", null));
        assertEquals(2, count("tb_event WHERE status='UNKNOWN'"));
        assertEquals(2, count("tb_event_signal"));
        assertEquals(4, published.size());
        var newer = send(cell("gate", START.plusSeconds(11).toString(),
            "Changed", "1", "8", "seq-a", "A"));
        assertEquals(first.eventId(), newer.eventId());
        assertEquals("ACTIVE", newer.eventStatus());
        assertEquals(3L, newer.eventRevision());
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq", "id1"})
    void resumptionNeedsOrderAgainstTheRemovalEvenWhenTheMovementSequenceAdvances(String strategy) {
        boolean id = strategy.equals("id1");
        configure(target(rule(strategy), null));
        start();
        var first = send(id ? identified(change("1", "1", "A"), "start") : change("1", "1", "A"));
        var removal = cell("gate", START.plusSeconds(7).toString(), "Deleted", null, null, null, null);
        assertEquals("UNKNOWN", send(removal).eventStatus());
        permit = permit.afterDeletion();
        var old = events.findSourceById(first.sourceId()).orElseThrow();
        var uncertain = cell("gate", null, "Changed", "1", "4", "seq-a", "A");
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, id ? identified(uncertain, "uncertain") : uncertain);
        assertEquals(old, events.findSourceById(first.sourceId()).orElseThrow());
        assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(2, published.size());
        var live = send(id ? identified(change("9", "1", "A"), "later") : change("9", "1", "A"));
        assertEquals(first.eventId(), live.eventId());
        assertEquals("ACTIVE", live.eventStatus());
        assertEquals(3, published.size());
    }

    @Test
    void clockPersistenceAndThePropertyFenceRollbackAsOneUnit() {
        start();
        var a = send(change("1", "1", "A"));
        var before = events.findEventById(a.eventId()).orElseThrow();
        var source = events.findSourceById(a.sourceId()).orElseThrow();
        var leases = db.queryForList("SELECT * FROM tb_event_subscription_lease");
        var removal = cell("gate", START.plusSeconds(7).toString(), "Deleted", null, "7", "seq-a", null);
        assertEquals(1, count("sqlite_master WHERE name='tb_event_subscription_clock'"));
        db.execute("""
            CREATE TRIGGER lose_clock AFTER INSERT ON tb_event_subscription_clock
            BEGIN SELECT RAISE(ABORT, 'injected after clock'); END
            """);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> send(removal));
        assertEquals(source, events.findSourceById(a.sourceId()).orElseThrow());
        assertEquals(before, events.findEventById(a.eventId()).orElseThrow());
        assertEquals(leases, db.queryForList("SELECT * FROM tb_event_subscription_lease"));
        assertEquals(0, count("tb_event_subscription_deletion"));
        assertEquals(0, count("tb_event_subscription_clock"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, published.size());
        db.execute("DROP TRIGGER lose_clock");
        assertEquals(Status.ACCEPTED, send(removal).status());
        permit = permit.afterDeletion();
        var clock = db.queryForList("SELECT * FROM tb_event_subscription_clock");
        assertEquals(1, clock.size());
        assertEquals(1, count("tb_event_subscription_clock WHERE sequence_scope='seq-a' AND source_version=2"));
        db.execute("DROP TABLE tb_event_subscription_sequence");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key='1.0.54-event-subscription-sequence'"));
        db.execute("DROP TABLE tb_event_subscription_clock");
        assertEquals(1, db.update("DELETE FROM schema_migration_history WHERE migration_key='1.0.53-event-subscription-clock'"));
        var initializer = new io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer();
        org.springframework.test.util.ReflectionTestUtils.setField(initializer, "dataSource", db.getDataSource());
        initializer.initSchemaIfEmpty();
        initializer.initSchemaIfEmpty();
        assertEquals(clock, db.queryForList("SELECT * FROM tb_event_subscription_clock"));
        assertEquals(Status.ACCEPTED, send(cell("gate", null, "Deleted", null, "8", "seq-a", null)).status());
        assertEquals(1, count("tb_event_subscription_deletion WHERE last_sequence='8' AND last_order_at IS NULL"));
        assertEquals(clock, db.queryForList("SELECT * FROM tb_event_subscription_clock"));
        var later = cell("gate", START.plusSeconds(9).toString(), "Deleted", null, "9", "seq-a", null);
        db.execute("""
            CREATE TRIGGER lose_newer_clock AFTER UPDATE ON tb_event_subscription_clock
            BEGIN SELECT RAISE(ABORT, 'injected while advancing clock'); END
            """);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> send(later));
        assertEquals(1, count("tb_event_subscription_deletion WHERE last_sequence='8' AND last_order_at IS NULL"));
        assertEquals(clock, db.queryForList("SELECT * FROM tb_event_subscription_clock"));
        assertEquals(2, published.size());
        db.execute("DROP TRIGGER lose_newer_clock");
        assertEquals(Status.ACCEPTED, send(later).status());
        assertEquals(1, count("tb_event_subscription_clock WHERE source_version=4"));
        assertEquals(1, count("tb_event_subscription_deletion WHERE last_sequence='9'"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(2, published.size());
    }

    @Test
    void aRemovalFenceMustCommitTogetherWithItsGapOrLeaveNoSideEffects() {
        start();
        var a = send(change("1", "1", "A"));
        var before = events.findEventById(a.eventId()).orElseThrow();
        var source = events.findSourceById(a.sourceId()).orElseThrow();
        var leases = db.queryForList("SELECT * FROM tb_event_subscription_lease");
        var removal = cell("gate", null, "Deleted", null, "7", "seq-a", null);
        db.execute("""
            CREATE TRIGGER lose_deletion_order AFTER INSERT ON tb_event_subscription_deletion
            BEGIN SELECT RAISE(ABORT, 'injected after fence'); END
            """);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> send(removal));
        assertEquals(source, events.findSourceById(a.sourceId()).orElseThrow());
        assertEquals(before, events.findEventById(a.eventId()).orElseThrow());
        assertEquals(leases, db.queryForList("SELECT * FROM tb_event_subscription_lease"));
        assertEquals(0, count("tb_event_subscription_deletion"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, published.size());
        db.execute("DROP TRIGGER lose_deletion_order");
        assertEquals(Status.ACCEPTED, send(removal).status());
        assertEquals(1, count("tb_event_subscription_deletion WHERE sequence_scope='seq-a' AND last_sequence='7'"));
        assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(2, published.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"snapshot", "delete", "activation"})
    void retainedSequenceAndItsSourceCommitTogether(String kind) {
        start();
        var a = send(change("1", "1", "A"));
        var source = events.findSourceById(a.sourceId()).orElseThrow();
        var event = events.findEventById(a.eventId()).orElseThrow();
        var lease = db.queryForList("SELECT * FROM tb_event_subscription_lease");
        var input = switch (kind) {
            case "snapshot" -> cell("gate", START.plusSeconds(4).toString(), "Initialized", "1", "4", "seq-b", null);
            case "delete" -> cell("gate", null, "Deleted", null, "4", "seq-a", null);
            default -> change("4", "1", "A");
        };
        String action = "snapshot".equals(kind) ? "INSERT" : "UPDATE";
        db.execute("CREATE TRIGGER lose_sequence AFTER " + action + " ON tb_event_subscription_sequence "
            + "BEGIN SELECT RAISE(ABORT, 'injected while retaining a reliable sequence'); END");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> send(input));
        assertEquals(source, events.findSourceById(a.sourceId()).orElseThrow());
        assertEquals(event, events.findEventById(a.eventId()).orElseThrow());
        assertEquals(lease, db.queryForList("SELECT * FROM tb_event_subscription_lease"));
        assertEquals(1, count("tb_event_subscription_sequence"));
        assertEquals(1, count("tb_event_subscription_sequence WHERE last_sequence='1' AND sequence_scope='seq-a'"));
        assertEquals(0, count("tb_event_subscription_deletion"));
        assertEquals(0, count("tb_event_subscription_clock"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, published.size());
        db.execute("DROP TRIGGER lose_sequence");
        assertEquals(Status.ACCEPTED, send(input).status());
        assertEquals(1, count("tb_event_subscription_sequence WHERE last_sequence='4'"));
        assertEquals("snapshot".equals(kind) ? 1 : 2, published.size());
        assertEquals("delete".equals(kind) ? 1 : 2, count("tb_event_signal"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void historicalMovementUsesItsOwnOrderButDoesNotRewindOtherScopes(boolean resume) {
        start();
        var first = send(change("1", "1", "A"));
        assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(2).toString(),
            "Initialized", "1", "100", "seq-a", null)).status());
        assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(3).toString(),
            "Initialized", "1", "1", "seq-b", null)).status());
        stop();
        start();
        var a = send(cell("gate", START.plusSeconds(4).toString(), "Changed", resume ? "1" : "0", "3", "seq-a", "A"));
        assertEquals(Status.ACCEPTED, a.status(), a.reason());
        assertEquals(first.eventId(), a.eventId());
        assertEquals(resume ? "ACTIVE" : "ENDED", a.eventStatus());
        var before = events.findSourceById(first.sourceId()).orElseThrow();
        assertEquals("seq-b", before.sequenceScope());
        assertEquals("1", before.lastSequence());
        assertEquals(1, count("tb_event_subscription_sequence WHERE last_sequence='100' AND sequence_scope='seq-a'"));
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, change("5", "1", resume ? "A" : "B"));
        assertEquals(before, events.findSourceById(first.sourceId()).orElseThrow());
        assertEquals(Status.ACCEPTED, send(change("101", "1", resume ? "A" : "B")).status());
        assertEquals(1, count("tb_event_subscription_sequence WHERE last_sequence='101' AND sequence_scope='seq-a'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"before", "equal", "after", "unknown", "sameScopeLaterTime", "sameScopeNewer"})
    void historicalRecoveryCanUpdateOnlyANewerCurrentBaseline(String timing) {
        configure(target(new OnvifCollectionProperties.TopicPolicy("on1-seq", List.of("Rule"), List.of(),
            List.of("seq-a", "seq-b", "seq-c"), null, "movements", true, false), null));
        start();
        var a = send(change("1", "1", "A"));
        assertEquals(Status.ACCEPTED, a.status());
        assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(2).toString(),
            "Initialized", "1", "100", "seq-a", null)).status());
        assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(3).toString(),
            "Initialized", "1", "1", "seq-b", null)).status());
        for (String id : db.queryForList("SELECT signal_id FROM tb_event_signal", String.class)) {
            String at = time.formatUtc30(START.plusSeconds(4));
            assertEquals(1, events.clearSignalDetailsConditional(id, at, at));
        }
        stop();
        connect();
        configure(target);
        start();
        boolean sameScope = timing.startsWith("sameScope");
        String scope = sameScope ? "seq-a" : "seq-b";
        String watermark = sameScope ? "101" : "2";
        assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(4).toString(),
            "Initialized", "1", watermark, scope, null)).status());
        String at = switch (timing) {
            case "before" -> START.plusSeconds(3).toString();
            case "equal" -> START.plusSeconds(4).toString();
            case "unknown" -> null;
            default -> START.plusSeconds(5).toString();
        };
        boolean newerCounter = "sameScopeNewer".equals(timing);
        boolean newer = "after".equals(timing) || newerCounter;
        var recovery = cell("gate", at, "Changed", "0", newerCounter ? "102" : "3", "seq-a", "A");
        var end = send(recovery);
        assertEquals(Status.ACCEPTED, end.status(), end.reason());
        assertEquals(a.eventId(), end.eventId());
        assertEquals("ENDED", end.eventStatus());
        assertEquals(3L, end.eventRevision());
        var state = events.findSourceById(a.sourceId()).orElseThrow();
        assertEquals(newer ? 0 : 1, state.baselineActive());
        assertEquals(scope, state.sequenceScope());
        assertEquals(newerCounter ? "102" : watermark, state.lastSequence());
        assertEquals(time.formatUtc30(START.plusSeconds(newer ? 5 : 4)), state.lastOrderAt());
        assertEquals(sameScope ? (newerCounter ? "102" : "101") : "100",
            db.queryForObject("SELECT last_sequence FROM tb_event_subscription_sequence WHERE sequence_scope='seq-a'", String.class));
        assertEquals(3, count("tb_event_signal WHERE detail_cleared_at IS NOT NULL AND source_sequence IS NULL"));
        assertEquals(Status.DUPLICATE, send(recovery).status());
        if (newer) {
            rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                cell("gate", START.plusMillis(4500).toString(), "Changed", "1", "1", "seq-c", null));
        }
        assertEquals(state, events.findSourceById(a.sourceId()).orElseThrow());
        assertEquals(3, published.size());
        assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(6).toString(),
            "Changed", "1", "2", "seq-c", null)).status());
        assertEquals(newer ? 2 : 1, count("tb_event"));
        assertEquals(newer ? 1 : 0, count("tb_event WHERE status='ACTIVE'"));
        assertEquals(newer ? 4 : 3, published.size());
    }

    @Test
    void endingHistoricalAWithAHigherSequenceMustNotPoisonBsIndependentOrder() {
        start();
        var a = send(change("1", "1", "A"));
        stop();
        start();
        var b = send(change("5", "1", "B"));
        assertEquals("ACTIVE", b.eventStatus());
        assertEquals("ENDED", send(change("100", "0", "A")).eventStatus());
        assertEquals("ENDED", events.findEventById(a.eventId()).orElseThrow().status());
        assertEquals(1, count("tb_event_subscription_sequence WHERE sequence_scope='seq-a' AND last_sequence='5'"));
        var end = send(change("6", "0", "B"));
        assertEquals(Status.ACCEPTED, end.status(), end.reason());
        assertEquals(b.eventId(), end.eventId());
        assertEquals("ENDED", end.eventStatus());
        assertEquals(1, count("tb_event_subscription_sequence WHERE sequence_scope='seq-a' AND last_sequence='6'"));
        assertEquals(2, count("tb_event WHERE status='ENDED'"));
        assertEquals(4, count("tb_event_signal"));
        assertEquals(5, published.size());
    }

    @Test
    void correlationCannotReactivateAPropertyBeforeItsConfirmedDeletion() {
        start();
        var a = send(change("1", "1", "A"));
        var first = cell("gate", null, "Deleted", null, "2", "seq-a", null);
        assertEquals("UNKNOWN", send(first).eventStatus());
        permit = permit.afterDeletion();
        assertEquals(Status.ACCEPTED, send(cell("gate", null, "Deleted", null, "5", "seq-a", null)).status());
        var interrupted = events.findSourceById(a.sourceId()).orElseThrow();
        var before = events.findEventById(a.eventId()).orElseThrow();
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, change("4", "1", "A"));
        assertEquals(interrupted, events.findSourceById(a.sourceId()).orElseThrow());
        assertEquals(before, events.findEventById(a.eventId()).orElseThrow());
        assertEquals(1, count("tb_event_signal"));
        assertEquals(2, published.size());
        var resumed = send(change("6", "1", "A"));
        assertEquals(a.eventId(), resumed.eventId());
        assertEquals("ACTIVE", resumed.eventStatus());
        assertEquals(3L, resumed.eventRevision());
        assertEquals(2, count("tb_event_signal"));
        assertEquals(3, published.size());
    }

    @Test
    void identityIsNotOrderAndConflictDetectionLastsUntilTrim() {
        configure(target(rule("id1"), null));
        start();
        var unordered = identified(cell("gate", null, "Changed", "1", null, null, "A"), "no-order");
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, unordered);
        assertEquals(0, count("tb_event_source_state"));
        var first = send(identified(change("1", "1", "A"), "one"));
        var conflict = identified(change("2", "0", "A"), "one");
        rejected(DeviceEventDiagnosticCode.DEDUP_FACT_CONFLICT, conflict);
        assertEquals(1, new DeviceEventRetentionManager(events)
            .clearSignalDetailsBatch(START.plusSeconds(3), START.plusSeconds(2), 8).cleared());
        var replay = send(conflict);
        assertEquals(Status.DUPLICATE, replay.status());
        assertEquals(first.eventId(), replay.eventId());
        assertEquals("ACTIVE", events.findEventById(first.eventId()).orElseThrow().status());
        assertEquals(1, count("tb_event_signal WHERE detail_cleared_at IS NOT NULL AND signal_type IS NULL"));
        assertEquals(1, published.size());
    }

    @Test
    void multiChannelSourceWithoutAnExplicitRoutingOrDeviceWideApprovalCannotFallBack() {
        registry.syncChannelRegistration("ONVIF", device.deviceId(), "ch-a", "physical-one");
        registry.syncChannelRegistration("ONVIF", device.deviceId(), "ch-b", "physical-two");
        assertTrue(gate.approved(target).isEmpty());
        assertEquals(0, count("tb_event_subscription_lease"));
        assertEquals(0, count("tb_event_source_state"));
    }

    @Test
    void anExplicitlyApprovedDeviceWidePropertyStaysAtTheParent() {
        registry.syncChannelRegistration("ONVIF", device.deviceId(), "ch-a", "physical-one");
        registry.syncChannelRegistration("ONVIF", device.deviceId(), "ch-b", "physical-two");
        var policy = new OnvifCollectionProperties.TopicPolicy("on1-time", List.of(), List.of(), List.of(),
            null, null, false, true);
        configure(target(null, policy));
        start();
        var result = send(new Notice(TOPICS_NAMESPACE, VIDEO, "Changed", START.toString(), List.of(),
            List.of(), List.of(pair("State", "true"))));
        assertEquals(Status.ACCEPTED, result.status(), result.reason());
        var source = events.findSourceById(result.sourceId()).orElseThrow();
        assertNull(source.channelId());
        assertNull(source.channelRegistrationId());
        assertEquals(device.registrationId(), source.registrationId());
    }

    @Test
    void changedChannelRoutingCannotSilentlyAcquireTheSamePolicy() {
        var a = registry.syncChannelRegistration("ONVIF", device.deviceId(), "ch-a", "physical-one");
        var b = registry.syncChannelRegistration("ONVIF", device.deviceId(), "ch-b", "physical-two");
        var first = new Channel("Rule", "gate", a.channelId(), a.channelRegistrationId(), a.authVersion());
        var moved = new Channel("Rule", "gate", b.channelId(), b.channelRegistrationId(), b.authVersion());
        configure(new Target("one", device.registrationId(), device.authVersion(), rule("on1-seq"), null, List.of(first)));
        start();
        assertEquals(Status.ACCEPTED, send(change("1", "1", "A")).status());
        stop();
        var altered = new Target("one", device.registrationId(), device.authVersion(), rule("on1-seq"), null, List.of(moved));
        assertTrue(ownership.claim(device, altered.digest(codec), Duration.ofSeconds(60)).isEmpty());
        assertNotEquals(target.digest(codec), altered.digest(codec));
    }

    @Test
    void deletionCannotCloseANewerObservationCommittedWhileItWaitedForTheSourceLock() {
        start();
        var initial = send(change("1", "1", "A"));
        var delayed = spy(ownership);
        doAnswer(invocation -> {
            var position = invocation.callRealMethod();
            assertEquals(2L, send(change("3", "1", "A")).eventRevision());
            return position;
        }).when(delayed).position(eq(permit), anyString());
        var waiting = new OnvifObservationService(gate, delayed, writer, codec, time, diagnostics);
        var deleted = cell("gate", null, "Deleted", null, "2", "seq-a", null);
        var result = waiting.receive(target, permit, "camera", deleted, now.get(), () -> true);
        assertEquals(Status.REJECTED, result.status());
        assertEquals(DeviceEventDiagnosticCode.UNORDERED_INPUT, result.diagnosticCode());
        assertEquals("ACTIVE", events.findEventById(initial.eventId()).orElseThrow().status());
        assertEquals(2, published.size());
        assertTrue(ownership.current(permit));
    }
}
