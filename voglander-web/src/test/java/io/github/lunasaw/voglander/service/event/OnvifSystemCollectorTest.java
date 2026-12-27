package io.github.lunasaw.voglander.service.event;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.io.IOException;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Batch;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Lifetime;
import io.github.lunasaw.voglander.service.event.OnvifSystemCollector.Phase;

class OnvifSystemCollectorTest extends OnvifCollectionFixture {
    private final AtomicLong ticks = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final TestProvider transport = new TestProvider();

    private Lifetime lifetime(long seconds) {
        return new Lifetime(START.toString(), START.plusSeconds(seconds).toString());
    }

    private void elapse(long seconds) {
        ticks.addAndGet(Duration.ofSeconds(seconds).toNanos());
        now.set(now.get().plusSeconds(seconds));
    }

    private final class TestProvider implements OnvifPullPoint {
        private final List<String> calls = new ArrayList<>();
        private boolean offline;
        private int topics = 1;
        private String broken = "";
        private Lifetime created = lifetime(60);
        private Lifetime renewed = lifetime(120);
        private Batch batch = new Batch(lifetime(50), List.of(change("1", "true", "A")), List.of());
        private Runnable onCreate = () -> {};
        private Runnable onPull = () -> {};
        private int releases;

        private void call(String method) throws IOException {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "remote call under write lock");
            calls.add(method);
            if (method.equals(broken)) throw new IOException("password DO-NOT-EXPOSE");
        }

        @Override
        public Session open(Target requested) throws IOException {
            assertEquals(target, requested);
            call("open");
            return new Session() {
                @Override public DeviceEventGapReasonEnum interruption() {
                    return offline ? DeviceEventGapReasonEnum.OFFLINE : null;
                }
                @Override public String cameraName() { return "camera"; }
                @Override public int capabilities() throws IOException {
                    call("properties");
                    return topics;
                }
                @Override public Lifetime subscribe(Duration ttl) throws IOException {
                    call("create");
                    assertEquals(Duration.ofMinutes(2), ttl);
                    onCreate.run();
                    return created;
                }
                @Override public void synchronize() throws IOException { call("sync"); }
                @Override public Batch pull(Duration wait, int limit) throws IOException {
                    assertEquals(Duration.ofSeconds(3), wait);
                    assertTrue(limit > 0 && limit <= 100);
                    call("pull");
                    onPull.run();
                    return batch;
                }
                @Override public Lifetime renew(Duration ttl) throws IOException {
                    assertEquals(Duration.ofMinutes(2), ttl);
                    call("renew");
                    return renewed;
                }
                @Override public void close() throws IOException {
                    releases++;
                    call("release");
                }
            };
        }
    }

    private OnvifSystemCollector.Loop loop() {
        return new OnvifSystemCollector(gate, ownership, observations, codec, diagnostics, transport, now::get, ticks::get)
            .loop(target, running::get);
    }

    @Test
    void emptyPullUpdatesOnlyHealthOfflineStopsTheNextCallAndCommitsGapBeforeRelease() {
        var task = loop();
        task.cycle();
        assertEquals(Phase.ACTIVE, task.health().phase());
        assertEquals(List.of("open", "properties", "create", "sync"), transport.calls);
        task.cycle();
        assertEquals(1, published.size());
        elapse(1);
        transport.batch = new Batch(lifetime(47), List.of(), List.of());
        task.cycle();
        assertEquals(START.plusSeconds(1), task.health().lastSuccessfulPull());
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
        assertEquals(1, count("tb_event_source_state WHERE continuity='LIVE' AND capture_epoch=1"));
        transport.offline = true;
        task.cycle();
        assertEquals(1, count("tb_event_source_state WHERE gap_reason='OFFLINE' AND capture_epoch=2"));
        assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        assertEquals(2, published.size());
        assertEquals(List.of("open", "properties", "create", "sync", "pull", "pull", "release"), transport.calls);
        task.close();
        assertEquals(1, transport.releases);
    }

    @Test
    void deniedCapabilityBadLifetimeUnavailableSyncAndErrorRetriesNeverActivate() {
        var task = loop();
        transport.topics = 2;
        Duration first = task.cycle();
        assertFalse(transport.calls.contains("create"));
        assertTrue(first.toMillis() >= 1000);
        assertEquals(Phase.BACKOFF, task.health().phase());
        transport.topics = 1;
        transport.created = new Lifetime("", "");
        assertTrue(task.cycle().compareTo(first) > 0);
        assertFalse(transport.calls.contains("sync"));
        transport.created = lifetime(1);
        task.cycle();
        transport.created = lifetime(4000);
        task.cycle();
        transport.created = lifetime(120);
        transport.broken = "sync";
        task.cycle();
        assertEquals(5, transport.releases);
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED' AND subscription_epoch=5"));
        assertEquals(0, count("tb_event_source_state"));
        assertFalse(diagnostics.recentRecords().toString().contains("DO-NOT-EXPOSE"));
        transport.broken = "";
        task.cycle();
        assertEquals(Phase.ACTIVE, task.health().phase());
        task.close();
    }

    @Test
    void renewalUsesCameraDeltaAndLocalMonotonicDeadlineAndFailureCannotFabricateEnd() {
        var task = loop();
        task.cycle();
        task.cycle();
        elapse(33);
        transport.renewed = new Lifetime("", START.plusSeconds(150).toString());
        task.cycle();
        assertTrue(transport.calls.contains("renew"));
        assertEquals(1, count("tb_event WHERE status='ACTIVE'"));
        transport.batch = new Batch(lifetime(36), List.of(), List.of());
        task.cycle();
        elapse(18);
        transport.broken = "renew";
        task.cycle();
        assertEquals(Phase.BACKOFF, task.health().phase());
        assertEquals(1, transport.releases);
        assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND ended_at IS NULL"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        task.close();
    }

    @Test
    void lateCreateAfterExpiryDoesNotSynchronizeOrActivateAndReaperReclaimsIt() {
        transport.onCreate = () -> elapse(90);
        var task = loop();
        task.cycle();
        assertFalse(transport.calls.contains("sync"));
        assertEquals(1, transport.releases);
        assertEquals(0, count("tb_event_subscription_lease WHERE lease_state='ACTIVE'"));
        assertEquals(1, ownership.recoverExpired(4, 32, Duration.ofSeconds(60)));
        task.close();
    }

    @Test
    void takeoverWhilePullingDiscardsBatchAndNeverReleasesSuccessor() {
        var task = loop();
        task.cycle();
        transport.onPull = () -> {
            elapse(70);
            connect();
            configure(target);
            start();
        };
        task.cycle();
        assertEquals(1, transport.releases);
        assertEquals(0, count("tb_event"));
        assertEquals(0, count("tb_event_signal"));
        assertTrue(ownership.current(permit));
        task.close();
        assertTrue(ownership.current(permit));
    }

    @Test
    void authChangeOrStopDuringPullRejectsTheEntireLateBatch() {
        var task = loop();
        task.cycle();
        transport.onPull = () -> running.set(false);
        task.cycle();
        assertEquals(0, count("tb_event_source_state"));
        assertEquals(1, transport.releases);
        task.close();
        running.set(true);
        task = loop();
        task.cycle();
        transport.onPull = () -> registry.rotateDeviceRegistration("ONVIF", device.deviceId(), "new", ZoneOffset.UTC);
        task.cycle();
        assertEquals(0, count("tb_event_signal"));
        assertEquals(2, transport.releases);
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        task.close();
    }

    @Test
    void deletionFencesTheBatchResynchronizesAndNeverClosesAnotherRule() {
        var task = loop();
        task.cycle();
        var other = cell("other", START.toString(), "Changed", "1", "1", "seq-a", "B");
        var deleted = cell("gate", null, "Deleted", null, "2", "seq-a", null);
        transport.batch = new Batch(lifetime(50), List.of(change("1", "1", "A"), other, deleted, change("3", "1", "C")),
            List.of(DeviceEventDiagnosticCode.OVERSIZE));
        task.cycle();
        assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.OVERSIZE));
        assertEquals(2, count("tb_event_signal"));
        assertEquals(1, count("tb_event WHERE status='UNKNOWN'"));
        assertEquals(1, count("tb_event WHERE status='ACTIVE'"));
        assertEquals(2, transport.calls.stream().filter("sync"::equals).count());
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='ACTIVE' AND subscription_epoch=2"));
        task.close();
    }

    @Test
    void validDatabaseLeaseDoesNotDependOnFastLocalWallTime() {
        try (var task = new OnvifSystemCollector(gate, ownership, observations, codec, diagnostics, transport,
                () -> now.get().plusSeconds(46), ticks::get).loop(target, running::get)) {
            task.cycle();
            task.cycle();
            assertEquals(1, task.health().accepted());
            assertEquals(1, count("tb_event WHERE status='ACTIVE'"));
            assertEquals(0, task.health().rejected());
            now.set(START.plusSeconds(45));
            transport.batch = new Batch(lifetime(50), List.of(change("2", "0", "A")), List.of());
            task.cycle();
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertEquals(0, count("tb_event WHERE status='ENDED'"));
        }
    }

    @Test
    void confirmedSynchronizationAlsoFencesEarlierUnseenActivity() {
        try (var task = loop()) {
            task.cycle();
            var deleted = cell("gate", null, "Deleted", null, "2", "seq-a", null);
            transport.batch = new Batch(lifetime(50), List.of(change("1", "1", "A"),
                cell("next", START.toString(), "Changed", "1", "1", "seq-a", "B"), deleted,
                cell("next", START.plusSeconds(5).toString(), "Changed", "0", "5", "seq-a", "B")), List.of());
            task.cycle();
            transport.batch = new Batch(lifetime(49), List.of(cell("next", START.plusSeconds(7).toString(),
                "Initialized", "0", "7", "seq-a", null)), List.of());
            task.cycle();
            assertEquals(2, count("tb_event WHERE status='UNKNOWN'"));
            transport.batch = new Batch(lifetime(48), List.of(cell("next", START.plusSeconds(4).toString(),
                "Changed", "1", "4", "seq-a", "C")), List.of());
            task.cycle();
            assertEquals(0, count("tb_event WHERE status='ACTIVE'"));
            assertEquals(2, count("tb_event_signal"));
        }
    }

    @Test
    void resynchronizationAfterALostRecoveryOnlyGapsTheConflictingProperty() {
        var task = loop();
        task.cycle();
        var a = change("1", "1", "A");
        var b = cell("other", START.toString(), "Changed", "1", "1", "seq-a", "B");
        var c = cell("still", START.toString(), "Changed", "1", "1", "seq-a", "C");
        var deleted = cell("gate", null, "Deleted", null, "2", "seq-a", null);
        var lost = cell("other", START.plusSeconds(2).toString(), "Changed", "0", "2", "seq-a", "B");
        transport.batch = new Batch(lifetime(50), List.of(a, b, c, deleted, lost), List.of());
        task.cycle();
        assertEquals(3, count("tb_event_signal"));
        assertEquals(2, count("tb_event WHERE status='ACTIVE'"));
        transport.batch = new Batch(lifetime(49), List.of(cell("other", START.plusSeconds(3).toString(),
            "Initialized", "0", "3", "seq-a", null)), List.of());
        task.cycle();
        assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
        assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND ended_at IS NULL"));
        assertEquals(1, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP'"));
        assertEquals(1, count("tb_event_source_state WHERE gap_reason='DELETED'"));
        assertEquals(1, count("tb_event_source_state WHERE continuity='LIVE' AND baseline_active=1"));
        assertEquals(0, count("tb_event WHERE status='ENDED'"));
        assertEquals(5, published.size());
        task.close();
    }

    @Test
    void oneSynchronizationAccountsForEveryIndependentLostRecoveryWithoutReplayingItsTail() {
        try (var task = loop()) {
            task.cycle();
            var input = new ArrayList<OnvifPullPoint.Notice>();
            input.add(change("1", "1", "A"));
            for (String name : List.of("one", "two", "unaffected")) {
                input.add(cell(name, START.toString(), "Changed", "1", "1", "seq-a", name));
            }
            input.add(cell("gate", null, "Deleted", null, "2", "seq-a", null));
            var snapshots = new ArrayList<OnvifPullPoint.Notice>();
            for (String name : List.of("one", "two")) {
                input.add(cell(name, START.plusSeconds(2).toString(), "Changed", "0", "2", "seq-a", name));
                snapshots.add(cell(name, START.plusSeconds(3).toString(), "Initialized", "0", "3", "seq-a", null));
                // Same received batch predates that property's new capture epoch.
                snapshots.add(cell(name, START.plusSeconds(4).toString(), "Changed", "1", "4", "seq-a", "next"));
            }
            transport.batch = new Batch(lifetime(50), input, List.of());
            task.cycle();
            assertEquals(4, count("tb_event_signal"));
            assertEquals(3, count("tb_event WHERE status='ACTIVE'"));
            transport.batch = new Batch(lifetime(49), snapshots, List.of());
            task.cycle();
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(3, count("tb_event WHERE status='UNKNOWN' AND ended_at IS NULL"));
            assertEquals(2, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP'"));
            assertEquals(4, count("tb_event_signal"));
            assertEquals(7, published.size());
            assertEquals(3, transport.calls.stream().filter("sync"::equals).count());
        }
    }

    private OnvifPullPoint.Notice deleted(String rule, String sequence) {
        return cell(rule, null, "Deleted", null, sequence, "seq-a", null);
    }

    private OnvifPullPoint.Notice activated(String rule) {
        return cell(rule, START.toString(), "Changed", "1", "1", "seq-a", rule);
    }

    private OnvifPullPoint.Notice ordered(String strategy, int order, String movement) {
        boolean sequence = !"on1-time".equals(strategy);
        var notice = cell("gate", START.plusSeconds(order).toString(), movement == null ? "Deleted" : "Changed",
            movement == null ? null : "1", sequence ? Integer.toString(order) : null, sequence ? "seq-a" : null, movement);
        return "id1".equals(strategy)
            ? append(notice, pair("NotificationId", "notice-" + order), pair("NotificationScope", "device-notices"))
            : notice;
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq/same", "id1/same", "on1-time/same", "on1-seq/next", "id1/next", "on1-time/next"})
    void laterDeletionOnAnInterruptedPropertyFencesStaleActivations(String scenario) {
        String strategy = scenario.substring(0, scenario.indexOf('/'));
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            var a = ordered(strategy, 1, "A");
            var first = ordered(strategy, 2, null);
            var last = ordered(strategy, 5, null);
            var same = scenario.endsWith("/same");
            transport.batch = new Batch(lifetime(50), same ? List.of(a, first, last) : List.of(a, first), List.of());
            task.cycle();
            if (!same) {
                elapse(1);
                transport.batch = new Batch(lifetime(49), List.of(last), List.of());
                task.cycle();
            }
            var prior = db.queryForList("SELECT * FROM tb_event");
            transport.batch = new Batch(lifetime(48), List.of(last, first, ordered(strategy, 4, "B")), List.of());
            task.cycle();
            assertAll(
                () -> assertEquals(Phase.ACTIVE, task.health().phase()),
                () -> assertEquals(1, count("tb_event_source_state WHERE capture_epoch=2 AND continuity='GAP' "
                    + "AND gap_reason='DELETED' AND state_version=3")),
                () -> assertEquals(time.formatUtc30(START.plusSeconds(5)),
                    db.queryForObject("SELECT last_order_at FROM tb_event_source_state", String.class)),
                () -> assertEquals("on1-time".equals(strategy) ? null : "5",
                    db.queryForObject("SELECT last_sequence FROM tb_event_source_state", String.class)),
                () -> assertEquals(1, count("tb_event_subscription_lease WHERE subscription_epoch=2 AND lease_state='ACTIVE'")),
                () -> assertEquals(2, transport.calls.stream().filter("sync"::equals).count()),
                () -> assertEquals(prior, db.queryForList("SELECT * FROM tb_event")),
                () -> assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL")),
                () -> assertEquals(1, count("tb_event_signal")),
                () -> assertEquals(2, published.size()));
            transport.batch = new Batch(lifetime(47), List.of(ordered(strategy, 6, "C")), List.of());
            task.cycle();
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(2, count("tb_event_signal"));
            assertEquals(3, published.size());
        }
    }

    @Test
    void aRepeatedDeletionAdvancesOnlyTheInterruptedPropertyWithoutDiscardingItsSiblings() {
        try (var task = loop()) {
            task.cycle();
            transport.batch = new Batch(lifetime(50), List.of(activated("a"), activated("b"), activated("c"),
                deleted("a", "2"), deleted("a", "7"), deleted("a", "4"), deleted("b", "2"),
                deleted("b", "5"), deleted("b", "5")), List.of());
            task.cycle();
            assertEquals(2, count("tb_event_source_state WHERE capture_epoch=2 AND last_sequence IN ('5','7')"));
            var gap = db.queryForList("SELECT source_id,gap_at,gap_reason,capture_epoch FROM tb_event_source_state "
                + "WHERE continuity='GAP' ORDER BY source_id");
            elapse(1);
            transport.batch = new Batch(lifetime(49), List.of(deleted("a", "8"), deleted("a", "8"),
                cell("b", null, "Changed", "1", "4", "seq-a", "old"),
                cell("c", START.plusSeconds(3).toString(), "Changed", "0", "3", "seq-a", "c")), List.of());
            task.cycle();
            assertEquals(gap, db.queryForList("SELECT source_id,gap_at,gap_reason,capture_epoch FROM tb_event_source_state "
                + "WHERE continuity='GAP' ORDER BY source_id"));
            assertEquals(1, count("tb_event_source_state WHERE last_sequence='8' AND state_version=4"));
            assertEquals(1, count("tb_event_source_state WHERE last_sequence='5' AND state_version=3"));
            assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
            assertEquals(1, count("tb_event WHERE status='ENDED' AND revision=2"));
            assertEquals(4, count("tb_event_signal"));
            assertEquals(6, published.size());
            assertEquals(2, transport.calls.stream().filter("sync"::equals).count());
        }
    }

    @Test
    void aPropertyCannotForgetANewerDeletionAfterOwnershipChanges() {
        try (var first = loop()) {
            first.cycle();
            transport.batch = new Batch(lifetime(50), List.of(activated("a")), List.of());
            first.cycle();
        }
        var gap = db.queryForList("SELECT gap_at,gap_reason,capture_epoch FROM tb_event_source_state");
        elapse(1);
        try (var next = loop()) {
            next.cycle();
            transport.batch = new Batch(lifetime(49), List.of(deleted("a", "7"),
                cell("a", null, "Changed", "1", "4", "seq-a", "old")), List.of());
            next.cycle();
            assertEquals(Phase.ACTIVE, next.health().phase());
            assertEquals(gap, db.queryForList("SELECT gap_at,gap_reason,capture_epoch FROM tb_event_source_state"));
            assertEquals(1, count("tb_event_source_state WHERE last_sequence='7' AND state_version=3"));
            assertEquals(1, count("tb_event"));
            assertEquals(1, count("tb_event_signal"));
            assertEquals(2, published.size());
        }
    }

    @Test
    void independentDeletionsInOneDeliveryCommitBeforeOneFence() {
        try (var task = loop()) {
            task.cycle();
            transport.batch = new Batch(lifetime(50), List.of(activated("a"), activated("b"), activated("c"),
                deleted("c", "0"), deleted("a", "2"), deleted("b", "3"), deleted("a", "2"),
                cell("c", null, "Deleted", "0", "4", "seq-a", null), deleted("c", "1"),
                cell("b", START.plusSeconds(4).toString(), "Changed", "1", "4", "seq-a", "next")), List.of());
            task.cycle();
            assertEquals(Phase.ACTIVE, task.health().phase());
            assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(2, count("tb_event_source_state WHERE gap_reason='DELETED' AND capture_epoch=2"));
            assertEquals(1, count("tb_event_source_state WHERE continuity='LIVE' AND state_version=1"));
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='ACTIVE' AND subscription_epoch=2"));
            assertEquals(3, count("tb_event_signal"));
            assertEquals(5, published.size());
            assertEquals(5, task.health().accepted());
            assertEquals(1, task.health().duplicates());
            assertEquals(4, task.health().rejected());
            assertEquals(2, transport.calls.stream().filter("sync"::equals).count());
        }
    }

    @Test
    void expirationDuringTheSecondDeletionRollsBackBothBeforeRecovery() {
        try (var task = loop()) {
            task.cycle();
            db.execute("""
                CREATE TRIGGER lose_fence AFTER UPDATE ON tb_event_source_state
                WHEN NEW.gap_reason='DELETED' AND
                    (SELECT count(*) FROM tb_event_source_state WHERE gap_reason='DELETED')=2
                BEGIN
                    UPDATE tb_event_subscription_lease SET lease_version=lease_version+1;
                END
                """);
            transport.batch = new Batch(lifetime(50), List.of(activated("a"), activated("b"),
                deleted("a", "2"), deleted("b", "3")), List.of());
            task.cycle();
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertEquals(2, task.health().accepted());
            assertEquals(0, count("tb_event_source_state WHERE gap_reason='DELETED'"));
            assertEquals(2, count("tb_event_source_state WHERE gap_reason='SUBSCRIPTION_LOST' AND last_sequence='1'"));
            assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
            assertEquals(2, count("tb_event_signal"));
            assertEquals(4, published.size());
            assertEquals(1, transport.calls.stream().filter("sync"::equals).count());
        }
    }

    @Test
    void aSecondPropertyRotationCannotEraseAnUnresolvedLossOnTheFirstSubscription() {
        try (var task = loop()) {
            task.cycle();
            transport.batch = new Batch(lifetime(50), List.of(activated("a"), activated("b"), activated("c"),
                activated("d"), deleted("a", "2"),
                cell("b", START.plusSeconds(2).toString(), "Changed", "0", "2", "seq-a", "b")), List.of());
            task.cycle();
            transport.batch = new Batch(lifetime(49), List.of(deleted("c", "2")), List.of());
            task.cycle();
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='ACTIVE' AND subscription_epoch=3"));
            assertEquals(2, count("tb_event WHERE status='ACTIVE'"));
            transport.batch = new Batch(lifetime(48), List.of(
                cell("b", START.plusSeconds(3).toString(), "Initialized", "0", "3", "seq-a", null)), List.of());
            task.cycle();
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(3, count("tb_event WHERE status='UNKNOWN' AND ended_at IS NULL"));
            assertEquals(1, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP' AND last_sequence='3'"));
            assertEquals(2, count("tb_event_source_state WHERE gap_reason='DELETED'"));
            assertEquals(4, count("tb_event_signal"));
            assertEquals(7, published.size());
            assertEquals(4, transport.calls.stream().filter("sync"::equals).count());
        }
    }

    @Test
    void anAlreadyInterruptedSiblingMustNotAbandonTheNewGenerationAfterACommittedDelete() {
        try (var original = loop()) {
            original.cycle();
            transport.batch = new Batch(lifetime(50), List.of(activated("offline")), List.of());
            original.cycle();
        }
        assertEquals(1, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP'"));
        try (var next = loop()) {
            next.cycle();
            transport.batch = new Batch(lifetime(50), List.of(activated("current"), activated("unaffected"),
                deleted("current", "2"), deleted("offline", "2")), List.of());
            next.cycle();
            assertEquals(Phase.ACTIVE, next.health().phase());
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(1, count("tb_event_source_state WHERE gap_reason='DELETED' AND capture_epoch=2"));
            assertEquals(1, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP' AND capture_epoch=2"));
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='ACTIVE'"));
            assertEquals(3, transport.calls.stream().filter("sync"::equals).count());
            transport.batch = new Batch(lifetime(49), List.of(
                cell("unaffected", START.plusSeconds(2).toString(), "Changed", "0", "2", "seq-a", "unaffected")),
                List.of());
            next.cycle();
            assertEquals(1, count("tb_event WHERE status='ENDED'"));
        }
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
    }

    @Test
    void policyMismatchMustNotLookLikeAnIdleStandby() {
        try (var held = loop()) {
            held.cycle();
            try (var idle = loop()) {
                idle.cycle();
                assertEquals(Phase.IDLE, idle.health().phase());
                assertEquals(0, diagnostics.count(DeviceEventDiagnosticCode.SOURCE_DRIFT));
            }
        }
        configure(target(rule("on1-time"), null));
        try (var mismatch = loop()) {
            mismatch.cycle();
            assertEquals(Phase.BACKOFF, mismatch.health().phase());
            assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.SOURCE_DRIFT));
            assertEquals(1, transport.calls.stream().filter("open"::equals).count());
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        }
    }

    private OnvifPullPoint.Notice scoped(String strategy, String property, String movement, String value,
                                          String scope, String sequence, int second) {
        String operation = value == null ? "Deleted" : movement == null ? "Initialized" : "Changed";
        var item = cell(property, START.plusSeconds(second).toString(), operation, value, sequence, scope, movement);
        return "id1".equals(strategy)
            ? append(item, pair("NotificationId", property + "-" + scope + "-" + sequence + "-" + second),
                pair("NotificationScope", "device-notices"))
            : item;
    }

    private void deliver(OnvifSystemCollector.Loop task, int second, OnvifPullPoint.Notice... notices) {
        elapse(second - Duration.between(START, now.get()).getSeconds());
        transport.batch = new Batch(lifetime(60 - second), List.of(notices), List.of());
        task.cycle();
        assertEquals(Phase.ACTIVE, task.health().phase());
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq/4", "on1-seq/7", "on1-seq/9", "on1-seq/mixed",
        "id1/4", "id1/7", "id1/9", "id1/mixed"})
    void discardedRecoveryMustAdvanceItsOwnDeletionScopeBeforeProvingALoss(String scenario) {
        String strategy = scenario.substring(0, scenario.indexOf('/'));
        String sequence = scenario.substring(scenario.indexOf('/') + 1);
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 2, scoped(strategy, "gate", "A", "1", "seq-a", "1", 1),
                scoped(strategy, "other", "X", "1", "seq-a", "2", 2));
            deliver(task, 7, scoped(strategy, "gate", null, null, "seq-a", "7", 7));
            deliver(task, 8, scoped(strategy, "gate", "B", "1", "seq-b", "1", 8));
            assertEquals(4, published.size());
            var b = events.findEventById(published.get(3).eventId()).orElseThrow();
            var source = events.findSourceById(b.sourceId()).orElseThrow();
            assertEquals("ACTIVE", b.status());
            assertEquals(1, b.revision());
            assertEquals("seq-b", source.sequenceScope());
            assertEquals(1, count("tb_event_subscription_deletion WHERE sequence_scope='seq-a' AND last_sequence='7'"));

            // X rotates the shared subscription. The discarded recovery uses the old scope
            // while B and the next synchronization use the new scope.
            var rotate = scoped(strategy, "other", null, null, "seq-a", "9", 9);
            if ("mixed".equals(sequence)) {
                deliver(task, 9, rotate, scoped(strategy, "gate", "B", "0", "seq-a", "4", 9),
                    scoped(strategy, "gate", "B", "0", "seq-a", "9", 9));
            } else {
                deliver(task, 9, rotate, scoped(strategy, "gate", "B", "0", "seq-a", sequence, 9));
            }
            assertEquals(5, published.size());
            assertEquals(b, events.findEventById(b.eventId()).orElseThrow());
            assertEquals(2, count("tb_event_subscription_deletion"));
            deliver(task, 10, scoped(strategy, "gate", null, "0", "seq-b", "2", 10));
            assertEquals(3, count("tb_event_signal"));
            assertEquals(0, count("tb_event WHERE ended_at IS NOT NULL"));
            if ("9".equals(sequence) || "mixed".equals(sequence)) {
                var interrupted = events.findEventById(b.eventId()).orElseThrow();
                assertEquals("UNKNOWN", interrupted.status());
                assertEquals(2, interrupted.revision());
                assertEquals(1, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP'"));
                assertEquals(6, published.size());
            } else {
                assertEquals(b, events.findEventById(b.eventId()).orElseThrow());
                assertEquals(source, events.findSourceById(b.sourceId()).orElseThrow());
                assertEquals(5, published.size());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq/timed", "on1-seq/time-only", "id1/timed", "id1/time-only",
        "on1-seq/backwards", "id1/backwards"})
    void aLaterUntimedDeletionDoesNotRemoveIndependentCrossScopeTimeEvidence(String scenario) {
        String strategy = scenario.substring(0, scenario.indexOf('/'));
        configure(target(rule(strategy), null));
        boolean timeOnly = scenario.endsWith("/time-only");
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped(strategy, "gate", "A", "1", "seq-a", "1", 1));
            deliver(task, 7, scoped(strategy, "gate", null, null,
                timeOnly ? null : "seq-a", timeOnly ? null : "7", 7));
            if (timeOnly) {
                deliver(task, 8, scoped(strategy, "gate", null, "0", "seq-a", "8", 8));
            }
            var last = scoped(strategy, "gate", null, null, "seq-a", "9", 3);
            if (!scenario.endsWith("/backwards")) {
                last = new OnvifPullPoint.Notice(last.namespaceUri(), last.path(), last.operation(), null,
                    last.sources(), last.keys(), last.data());
            }
            deliver(task, 9, last);
            assertEquals(1, count("tb_event_subscription_deletion WHERE last_sequence='9'"));
            if (last.deviceTime() == null) {
                assertEquals(1, count("tb_event_subscription_deletion WHERE last_sequence='9' AND last_order_at IS NULL"));
            }
            var before = db.queryForList("SELECT * FROM tb_event_source_state");
            assertEquals(2, published.size());
            for (int stale : List.of(4, 7)) {
                deliver(task, 10, scoped(strategy, "gate", "B", "1", "seq-b", "1", stale));
                assertEquals(before, db.queryForList("SELECT * FROM tb_event_source_state"));
                assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
                assertEquals(1, count("tb_event"));
                assertEquals(timeOnly ? 2 : 1, count("tb_event_signal"));
                assertEquals(2, published.size());
            }
            deliver(task, 11, scoped(strategy, "gate", "B", "1", "seq-b", "1", 11));
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
            assertEquals(timeOnly ? 3 : 2, count("tb_event_signal"));
            assertEquals(3, published.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "on1-seq/delete/4", "on1-seq/delete/7", "on1-seq/delete/9", "id1/delete/4", "id1/delete/7", "id1/delete/9",
        "on1-seq/tail/4", "on1-seq/tail/7", "on1-seq/tail/9", "id1/tail/4", "id1/tail/7", "id1/tail/9",
        "on1-seq/false/4", "on1-seq/false/7", "on1-seq/false/9", "id1/false/4", "id1/false/7", "id1/false/9",
        "on1-seq/true/4", "on1-seq/true/7", "on1-seq/true/9", "id1/true/4", "id1/true/7", "id1/true/9"})
    void activeOrderMustSurviveASourceOnlySnapshot(String scenario) {
        String[] parts = scenario.split("/");
        String strategy = parts[0];
        String action = parts[1];
        String order = parts[2];
        boolean newer = "9".equals(order);
        boolean sibling = "tail".equals(action) || "false".equals(action);
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 7, scoped(strategy, "gate", "A", "1", "seq-a", "7", 7),
                scoped(strategy, "other", "X", "1", "seq-a", "1", 7));
            deliver(task, 8, scoped(strategy, "gate", null, "1", "seq-b", "1", 8));
            var active = events.findEventById(published.get(0).eventId()).orElseThrow();
            var source = events.findSourceById(active.sourceId()).orElseThrow();
            assertEquals("7", active.lastSequence());
            assertEquals("seq-a", active.sequenceScope());
            assertEquals("1", source.lastSequence());
            assertEquals("seq-b", source.sequenceScope());
            assertEquals(3, count("tb_event_signal"));
            assertEquals(2, published.size());

            // The source's newer wall clock alone cannot override the active event's same-scope sequence.
            if (sibling) {
                boolean checkTail = "tail".equals(action);
                deliver(task, 9, scoped(strategy, "other", null, null, "seq-a", "9", 9),
                    scoped(strategy, "gate", "A", "0", checkTail ? "seq-a" : "seq-b", checkTail ? order : "2", 9));
                assertEquals(source, events.findSourceById(active.sourceId()).orElseThrow());
                assertEquals(3, published.size());
                deliver(task, 10, scoped(strategy, "gate", null, "0", checkTail ? "seq-b" : "seq-a",
                    checkTail ? "2" : order, 10));
            } else {
                deliver(task, 9, scoped(strategy, "gate", null, "true".equals(action) ? "1" : null, "seq-a", order, 9));
            }
            var after = events.findSourceById(active.sourceId()).orElseThrow();
            var observed = events.findEventById(active.eventId()).orElseThrow();
            boolean baseline = newer && "true".equals(action);
            boolean gap = newer && !baseline;
            if (!newer) {
                assertEquals(source, after);
                assertEquals(active, observed);
            } else if (baseline) {
                assertEquals("seq-a", after.sequenceScope());
                assertEquals("9", after.lastSequence());
                assertEquals(active, observed);
            } else {
                assertEquals("UNKNOWN", observed.status());
                assertEquals(2, observed.revision());
                assertEquals(sibling ? "OBSERVATION_GAP" : "DELETED", after.gapReason());
                assertEquals(source.captureEpoch() + 1, after.captureEpoch());
            }
            int deletions = sibling || newer && "delete".equals(action) ? 1 : 0;
            assertEquals(deletions, count("tb_event_subscription_deletion"));
            assertEquals(deletions, count("tb_event_subscription_clock"));
            assertEquals(1, count("tb_event_subscription_lease WHERE subscription_epoch=" + (1 + deletions)));
            assertEquals(baseline ? 4 : 3, count("tb_event_signal"));
            assertEquals(0, count("tb_event WHERE ended_at IS NOT NULL"));
            assertEquals((sibling ? 3 : 2) + (gap ? 1 : 0), published.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "on1-seq/4", "on1-seq/7", "on1-seq/9", "id1/4", "id1/7", "id1/9", "on1-time/4", "on1-time/7", "on1-time/9"})
    void olderRemovalInEitherBatchOrderCannotSuppressAValidMovement(String scenario) {
        String[] parts = scenario.split("/");
        String strategy = parts[0];
        String order = parts[1];
        boolean newer = "9".equals(order);
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            List<String> names = List.of("forward", "reversed", "separate");
            for (String name : names) {
                deliver(task, 7, scoped(strategy, name, "A", "1", "seq-a", "7", 7));
            }
            for (String name : names) {
                deliver(task, 8, scoped(strategy, name, null, "1", "seq-b", "1", 8));
            }
            assertEquals(3, count("tb_event WHERE status='ACTIVE' AND last_sequence='7' AND revision=1"));
            assertEquals(3, count("tb_event_source_state WHERE last_sequence='1' AND sequence_scope='seq-b'"));
            for (String name : names) {
                var first = scoped(strategy, name, null, null, "seq-b", "2", 9);
                var second = scoped(strategy, name, null, null, "seq-a", order, 11);
                switch (name) {
                    case "forward" -> deliver(task, 11, first, second);
                    case "reversed" -> deliver(task, 11, second, first);
                    default -> {
                        deliver(task, 11, first);
                        deliver(task, 11, second);
                    }
                }
            }
            assertEquals(3, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
            assertEquals(6, count("tb_event_signal"));
            assertEquals(6, published.size());
            assertEquals(3, count("tb_event_subscription_deletion WHERE sequence_scope='seq-" + (newer ? "a" : "b") + "'"));
            assertEquals(0, count("tb_event_subscription_deletion WHERE last_sequence IN ('4','7')"));
            if (!newer) {
                assertEquals(3, count("tb_event_source_state WHERE state_version=3 AND last_sequence='2'"));
                assertEquals(3, count("tb_event_subscription_clock"));
            }
            for (String name : names) {
                var b = scoped(strategy, name, "B", "1", "seq-b", "3", 10);
                deliver(task, 12, b);
                deliver(task, 12, b);
            }
            assertEquals(newer ? 0 : 3, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(newer ? 6 : 9, count("tb_event_signal"));
            assertEquals(newer ? 6 : 9, published.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "on1-seq/4", "on1-seq/7", "on1-seq/9", "id1/4", "id1/7", "id1/9", "on1-time/4", "on1-time/7", "on1-time/9"})
    void priorScopeSurvivesInterruptionAndResync(String scenario) {
        String[] parts = scenario.split("/");
        String strategy = parts[0];
        String order = parts[1];
        boolean newer = "9".equals(order);
        configure(target(rule(strategy), null));
        List<String> names = List.of("activation", "truth", "falsehood", "recovery");
        try (var task = loop()) {
            task.cycle();
            for (String name : names) {
                deliver(task, 7, scoped(strategy, name, "A", "1", "seq-a", "7", 7));
            }
            for (String name : names) {
                deliver(task, 8, scoped(strategy, name, null, "1", "seq-b", "1", 8));
            }
            for (String name : names) {
                deliver(task, 9, scoped(strategy, name, null, null, "seq-b", "2", 9));
            }
            assertEquals(4, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
            assertEquals(4, count("tb_event_source_state WHERE state_version=3 AND last_sequence='2'"));
            assertEquals(8, published.size());
            assertEquals(8, count("tb_event_signal"));
            for (String name : names) {
                String movement = "activation".equals(name) || "recovery".equals(name) ? "B" : null;
                String value = "falsehood".equals(name) || "recovery".equals(name) ? "0" : "1";
                deliver(task, 10, scoped(strategy, name, movement, value, "seq-a", order, 10));
            }
            assertEquals(newer ? 0 : 4, count("tb_event_source_state WHERE continuity='GAP' AND state_version=3"));
            assertEquals(newer ? 4 : 0, count("tb_event_source_state WHERE last_sequence='9' AND sequence_scope='seq-a'"));
            assertEquals(newer ? 12 : 8, count("tb_event_signal"));
            assertEquals(newer ? 9 : 8, published.size());
            assertEquals(4, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
            deliver(task, 11, scoped(strategy, "truth", "C", "1", "seq-a", "10", 11));
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq", "id1", "on1-time"})
    void retainedScopeDoesNotRelyOnMutableEventsOrSignalDetails(String strategy) {
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 7, scoped(strategy, "gate", null, "0", "seq-a", "90071992547409931", 7));
            deliver(task, 8, scoped(strategy, "gate", null, "0", "seq-b", "1", 8));
            assertEquals(0, count("tb_event"));
            assertEquals(2, count("tb_event_signal"));
            var cutoff = time.formatUtc30(START.plusSeconds(9));
            for (var id : db.queryForList("SELECT signal_id FROM tb_event_signal", String.class)) {
                assertEquals(1, events.clearSignalDetailsConditional(id, cutoff, cutoff));
            }
            assertEquals(2, count("tb_event_signal WHERE source_sequence IS NULL AND detail_cleared_at IS NOT NULL"));
        }
        connect();
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            var before = db.queryForList("SELECT * FROM tb_event_source_state");
            deliver(task, 10, scoped(strategy, "gate", "B", "1", "seq-a", "90071992547409930", 10));
            assertEquals(before, db.queryForList("SELECT * FROM tb_event_source_state"));
            assertEquals(0, count("tb_event"));
            assertEquals(2, count("tb_event_signal"));
            assertTrue(published.isEmpty());
            deliver(task, 11, scoped(strategy, "gate", "B", "1", "seq-a", "100000000000000000", 11));
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(3, count("tb_event_signal"));
            assertEquals(1, published.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq", "on1-time", "id1"})
    void discardedTailAndConfirmationMustAdvanceTheEarlierSnapshotScope(String strategy) {
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            var properties = List.of("stale-tail", "stale-proof", "valid", "sibling");
            for (String name : properties) {
                deliver(task, 7, scoped(strategy, name, null, "0", "seq-a", "7", 7));
            }
            for (String name : properties) {
                deliver(task, 8, scoped(strategy, name, "B", "1", "seq-b", "1", 8));
            }
            assertEquals(4, count("tb_event WHERE status='ACTIVE' AND sequence_scope='seq-b'"));
            deliver(task, 9, scoped(strategy, "sibling", null, null, "seq-b", "2", 9),
                scoped(strategy, "stale-tail", "B", "0", "seq-a", "4", 9),
                scoped(strategy, "stale-proof", "B", "0", "seq-b", "2", 9),
                scoped(strategy, "valid", "B", "0", "seq-a", "8", 9));
            assertEquals(5, published.size());
            deliver(task, 10, scoped(strategy, "stale-tail", null, "0", "seq-b", "3", 10),
                scoped(strategy, "stale-proof", null, "0", "seq-a", "7", 10),
                scoped(strategy, "valid", null, "0", "seq-b", "3", 10));
            assertEquals(1, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP'"));
            assertEquals(1, count("tb_event_source_state WHERE gap_reason='DELETED'"));
            assertEquals(2, count("tb_event_source_state WHERE baseline_active=1 AND state_version=2"));
            assertEquals(2, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
            assertEquals(0, count("tb_event WHERE ended_at IS NOT NULL"));
            assertEquals(8, count("tb_event_signal"));
            assertEquals(6, published.size());
        }
    }

    private OnvifPullPoint.Notice unlinkedChange(String strategy, String value, int second) {
        var n = scoped(strategy, "gate", null, value, "seq-a", Integer.toString(second), second);
        return new OnvifPullPoint.Notice(n.namespaceUri(), n.path(), "Changed", n.deviceTime(), n.sources(), n.keys(), n.data());
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq/ambiguous", "id1/ambiguous", "on1-seq/only", "id1/only",
        "on1-seq/linked", "id1/linked", "on1-seq/other", "id1/other"})
    void unidentifiedTailMustNotDisambiguateConcurrentMovements(String scenario) {
        String strategy = scenario.substring(0, scenario.indexOf('/'));
        boolean prior = !scenario.endsWith("/only");
        boolean linked = scenario.endsWith("/linked");
        boolean other = scenario.endsWith("/other");
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped(strategy, "other", "X", "1", "seq-a", "1", 1));
            if (prior) {
                deliver(task, 2, scoped(strategy, "gate", "A", "1", "seq-a", "2", 2));
                deliver(task, 7, scoped(strategy, "gate", null, null, "seq-a", "7", 7));
            }
            deliver(task, 8, linked || other ? scoped(strategy, "gate", "B", "1", "seq-a", "8", 8)
                : unlinkedChange(strategy, "1", 8));
            var b = events.findEventById(published.get(published.size() - 1).eventId()).orElseThrow();
            var source = events.findSourceById(b.sourceId()).orElseThrow();
            assertEquals("ACTIVE", b.status());
            assertEquals(prior ? 4 : 2, published.size());
            deliver(task, 9, scoped(strategy, "other", null, null, "seq-a", "9", 9),
                linked || other ? scoped(strategy, "gate", linked ? "B" : "A", "0", "seq-a", "9", 9)
                    : unlinkedChange(strategy, "0", 9));
            deliver(task, 10, scoped(strategy, "gate", null, "0", "seq-a", "11", 10));
            if (linked || !prior) {
                var interrupted = events.findEventById(b.eventId()).orElseThrow();
                assertEquals("UNKNOWN", interrupted.status());
                assertEquals(2, interrupted.revision());
                assertEquals(prior ? 6 : 4, published.size());
            } else {
                assertEquals(b, events.findEventById(b.eventId()).orElseThrow());
                assertEquals(source, events.findSourceById(b.sourceId()).orElseThrow());
                assertEquals(5, published.size());
            }
            assertEquals(0, count("tb_event WHERE ended_at IS NOT NULL"));
            assertEquals(prior ? 3 : 2, count("tb_event_signal"));
            assertEquals(prior ? 2 : 1, count("tb_event_subscription_deletion"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq/history", "id1/history", "on1-seq/earlier", "id1/earlier",
        "on1-seq/snapshot", "id1/snapshot", "on1-seq/newer", "id1/newer"})
    void discardedRecoveryMustSurviveEarlierIndependentUpdates(String scenario) {
        String strategy = scenario.split("/")[0];
        boolean history = scenario.endsWith("/history");
        boolean snapshot = scenario.endsWith("/snapshot");
        boolean newer = scenario.endsWith("/newer");
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped(strategy, "other", "X", "1", "seq-a", "1", 1));
            deliver(task, 2, scoped(strategy, "gate", "A", "1", "seq-a", "2", 2));
            var a = published.get(1).eventId();
            deliver(task, 7, scoped(strategy, "gate", null, null, "seq-a", "7", 7));
            deliver(task, 8, scoped(strategy, "gate", "B", "1", "seq-a", "8", 8));
            var b = published.get(3).eventId();
            deliver(task, 10, scoped(strategy, "other", null, null, "seq-a", "10", 10),
                scoped(strategy, "gate", "B", "0", "seq-a", "10", 10));
            assertEquals(5, published.size());
            assertEquals(3, count("tb_event_signal"));
            int second = newer ? 11 : 9;
            deliver(task, 11, history ? scoped(strategy, "gate", "A", "0", "seq-a", "3", 3)
                : scoped(strategy, "gate", snapshot ? null : "B", "1", "seq-a", Integer.toString(second), second));
            var prior = events.findEventById(b).orElseThrow();
            assertEquals(history ? "ENDED" : "UNKNOWN", events.findEventById(a).orElseThrow().status());
            assertEquals("ACTIVE", prior.status());
            assertEquals(history || snapshot ? 1 : 2, prior.revision());
            assertEquals(4, count("tb_event_signal"));
            int before = published.size();
            deliver(task, 12, scoped(strategy, "gate", null, "0", "seq-a", "12", 12));
            var after = events.findEventById(b).orElseThrow();
            assertEquals(newer ? "ACTIVE" : "UNKNOWN", after.status());
            assertEquals(prior.revision() + (newer ? 0 : 1), after.revision());
            assertNull(after.endedAt());
            assertEquals(before + (newer ? 0 : 1), published.size());
            assertEquals(newer ? 0 : 1, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP'"));
            assertEquals(4, count("tb_event_signal"));
            assertEquals(history ? 1 : 0, count("tb_event WHERE ended_at IS NOT NULL"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conflictingNotificationIdCannotProveLoss(boolean conflict) {
        configure(target(rule("id1"), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped("id1", "gate", "B", "1", "seq-a", "1", 1),
                scoped("id1", "other", "X", "1", "seq-a", "1", 1));
            var b = published.get(0).eventId();
            deliver(task, 2, scoped("id1", "other", null, null, "seq-a", "2", 2),
                scoped("id1", "gate", "B", "0", "seq-a", "2", 2));
            var before = db.queryForList("SELECT * FROM tb_event_source_state ORDER BY source_id");
            var proof = append(scoped("on1-seq", "gate", null, "0", "seq-a", "3", 3),
                pair("NotificationId", conflict ? "gate-seq-a-2-2" : "gate-seq-a-3-3"),
                pair("NotificationScope", "device-notices"));
            deliver(task, 3, proof);
            assertEquals(conflict ? "ACTIVE" : "UNKNOWN", events.findEventById(b).orElseThrow().status());
            assertEquals(conflict ? 3 : 4, published.size());
            assertEquals(2, count("tb_event_signal"));
            if (conflict) {
                assertEquals(before, db.queryForList("SELECT * FROM tb_event_source_state ORDER BY source_id"));
                assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.DEDUP_FACT_CONFLICT));
                // Neither competing fact was ever committed. A new key cannot rehabilitate the disputed proof.
                deliver(task, 4, scoped("id1", "gate", null, "0", "seq-a", "4", 4));
                assertEquals("ACTIVE", events.findEventById(b).orElseThrow().status());
                assertEquals(3, published.size());
                assertEquals(2, count("tb_event_signal"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq", "id1", "on1-time"})
    void historicalRecoveryBehindLiveSynchronizationDoesNotResetTrueBaseline(String strategy) {
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped(strategy, "gate", "A", "1", "seq-a", "1", 1));
            deliver(task, 2, scoped(strategy, "gate", null, null, "seq-a", "2", 2));
            deliver(task, 10, scoped(strategy, "gate", null, "1", "seq-a", "10", 10));
            assertEquals(1, count("tb_event_source_state WHERE baseline_active=1 AND last_sequence='10'"));
            deliver(task, 11, scoped(strategy, "gate", "A", "0", "seq-a", "3", 3));
            assertEquals(1, count("tb_event WHERE status='ENDED' AND revision=3 AND last_sequence='3'"));
            assertEquals(1, count("tb_event_source_state WHERE baseline_active=1 AND last_sequence='10'"));
            deliver(task, 12, unlinkedChange(strategy, "1", 12));
            assertEquals(1, count("tb_event"));
            assertEquals(1, count("tb_event_source_state WHERE baseline_active=1 AND last_sequence='12'"));
            assertEquals(4, count("tb_event_signal"));
            assertEquals(3, published.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-time/active", "on1-time/unknown", "on1-time/update", "on1-seq/active",
        "on1-seq/unknown", "id1/active", "id1/unknown"})
    void rolledBackClockCannotSupplyATimeBasedNotificationKey(String scenario) {
        String strategy = scenario.split("/")[0];
        boolean unknown = scenario.endsWith("/unknown");
        boolean update = scenario.endsWith("/update");
        boolean timeKey = "on1-time".equals(strategy);
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 10, scoped(strategy, "gate", "A", "1", "seq-a", "1", 10));
            if (unknown) {
                deliver(task, 11, scoped(strategy, "gate", null, null, "seq-a", "2", 11));
            }
            var before = db.queryForList("SELECT * FROM tb_event_source_state");
            var event = db.queryForList("SELECT * FROM tb_event");
            deliver(task, 12, scoped(strategy, "gate", "A", update ? "1" : "0", "seq-a", "3", 5));
            if (timeKey) {
                assertEquals(event, db.queryForList("SELECT * FROM tb_event"));
                assertEquals(before, db.queryForList("SELECT * FROM tb_event_source_state"));
                assertEquals(1, count("tb_event_signal"));
                assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME));
                assertEquals(unknown ? 2 : 1, published.size());
                deliver(task, 13, scoped(strategy, "gate", "A", update ? "1" : "0", "seq-a", "3", 13));
                assertEquals(1, count("tb_event WHERE status='" + (update ? "ACTIVE" : "ENDED") + "'"));
            } else {
                assertEquals(1, count("tb_event WHERE status='ENDED' AND ended_at IS NULL"));
            }
            assertEquals(2, count("tb_event_signal"));
            assertEquals(unknown ? 3 : 2, published.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-time/proof", "on1-time/tail", "on1-time/legal", "id1/legal", "on1-seq/legal"})
    void discardedAndConfirmingTimesAreCheckedIndependently(String scenario) {
        String strategy = scenario.split("/")[0];
        boolean valid = scenario.endsWith("/legal");
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 10, scoped(strategy, "gate", "B", "1", "seq-a", "1", 10),
                scoped(strategy, "other", "X", "1", "seq-a", "1", 10));
            var b = published.get(0).eventId();
            deliver(task, 11, scoped(strategy, "other", null, null, "seq-a", "2", 11),
                scoped(strategy, "gate", "B", "0", "seq-a", "2", scenario.endsWith("/tail") ? 5 : 11));
            deliver(task, 12, scoped(strategy, "gate", null, "0", "seq-a", "3", scenario.endsWith("/proof") ? 5 : 12));
            assertEquals(valid ? "UNKNOWN" : "ACTIVE", events.findEventById(b).orElseThrow().status());
            assertEquals(valid ? 4 : 3, published.size());
            assertEquals(2, count("tb_event_signal"));
            if (scenario.endsWith("/proof")) {
                assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME));
                deliver(task, 13, scoped(strategy, "gate", null, "0", "seq-a", "4", 13));
                assertEquals("UNKNOWN", events.findEventById(b).orElseThrow().status());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq", "id1", "on1-time"})
    void lateRecoveryCannotLiftAnEarlierAmbiguity(String strategy) {
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped(strategy, "other", "X", "1", "seq-a", "1", 1));
            deliver(task, 2, scoped(strategy, "gate", "A", "1", "seq-a", "2", 2));
            deliver(task, 7, scoped(strategy, "gate", null, null, "seq-a", "7", 7));
            deliver(task, 8, unlinkedChange(strategy, "1", 8));
            var b = events.findEventById(published.get(3).eventId()).orElseThrow();
            deliver(task, 9, scoped(strategy, "other", null, null, "seq-a", "9", 9),
                unlinkedChange(strategy, "0", 9));
            deliver(task, 10, scoped(strategy, "gate", "A", "0", "seq-a", "3", 3));
            assertEquals(1, count("tb_event WHERE status='ENDED' AND revision=3"));
            deliver(task, 11, scoped(strategy, "gate", null, "0", "seq-a", "11", 11));
            assertEquals(b, events.findEventById(b.eventId()).orElseThrow());
            assertEquals(4, count("tb_event_signal"));
            assertEquals(6, published.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"snapshot", "close", "update", "resume"})
    void timeKeyMustAlsoRespectTheLastTrustedObservation(String step) {
        configure(target(rule("on1-time"), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped("on1-time", "gate", "B", "1", "seq-a", "1", 1));
            deliver(task, 10, scoped("on1-time", "gate", "B", "1", "seq-a", "2", 10));
            if ("resume".equals(step)) {
                deliver(task, 11, scoped("on1-time", "gate", null, null, "seq-a", "3", 11));
            }
            var before = db.queryForList("SELECT * FROM tb_event_source_state");
            var event = db.queryForList("SELECT * FROM tb_event");
            int prior = published.size();
            deliver(task, 12, scoped("on1-time", "gate", "snapshot".equals(step) ? null : "B",
                "close".equals(step) ? "0" : "1", "seq-a", "4", 5));
            assertEquals(prior, published.size());
            assertEquals(2, count("tb_event_signal"));
            assertEquals(event, db.queryForList("SELECT * FROM tb_event"));
            assertEquals(before, db.queryForList("SELECT * FROM tb_event_source_state"));
            assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"on1-seq/duplicate", "id1/duplicate", "on1-seq/conflict", "id1/conflict",
        "on1-time/conflict", "id1/retransmit", "id1/independent"})
    void recoveryEvidenceIsNotStrongerThanItsNotificationKey(String scenario) {
        String strategy = scenario.split("/")[0];
        boolean conflict = scenario.endsWith("/conflict");
        boolean retransmit = scenario.endsWith("/retransmit");
        boolean independent = scenario.endsWith("/independent");
        configure(target(rule(strategy), null));
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped(strategy, "gate", "B", "1", "seq-a", "1", 1),
                scoped(strategy, "other", "X", "1", "seq-a", "1", 1));
            var b = published.get(0).eventId();
            var lost = scoped(strategy, "gate", "B", "0", "seq-a", "2", 2);
            var second = lost;
            if ("on1-time".equals(strategy)) {
                second = scoped(strategy, "gate", "B", "0", "seq-a", "3", 2);
            } else if (conflict || independent) {
                second = scoped("on1-seq", "gate", "B", "0", "seq-a", "2", 3);
                if ("id1".equals(strategy)) {
                    second = append(second, pair("NotificationId", "gate-seq-a-2-2"),
                        pair("NotificationScope", "device-notices"));
                }
            }
            var control = independent ? scoped(strategy, "gate", "B", "0", "seq-a", "4", 4) : lost;
            deliver(task, 4, scoped(strategy, "other", null, null, "seq-a", "2", 2), lost, second, control);
            assertEquals(2, count("tb_event_signal"));
            assertEquals(3, published.size());
            deliver(task, 5, retransmit ? lost : scoped(strategy, "gate", null, "0", "seq-a", "5", 5));
            assertEquals(conflict ? "ACTIVE" : retransmit ? "ENDED" : "UNKNOWN",
                events.findEventById(b).orElseThrow().status());
            assertEquals(conflict ? 3 : 4, published.size());
            assertEquals(retransmit ? 3 : 2, count("tb_event_signal"));
            assertEquals(conflict || independent ? 1 : 0, diagnostics.count(DeviceEventDiagnosticCode.DEDUP_FACT_CONFLICT));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"same/active", "same/snapshot", "later/active", "later/snapshot", "other/source"})
    void notificationIdentityIsScopedToThePropertyAcrossSuccessiveFences(String scenario) {
        configure(target(rule("id1"), null));
        boolean later = scenario.startsWith("later");
        boolean unrelated = scenario.startsWith("other");
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped("id1", "gate", "B", "1", "seq-a", "1", 1),
                scoped("id1", "x", "X", "1", "seq-a", "1", 1),
                scoped("id1", "y", "Y", "1", "seq-a", "1", 1));
            var b = published.get(0).eventId();
            var lost = scoped("id1", "gate", "B", "0", "seq-a", "2", 2);
            var other = append(scoped("on1-seq", unrelated ? "y" : "gate", scenario.endsWith("snapshot") ? null : "B",
                    "1", "seq-a", "3", 3), pair("NotificationId", "gate-seq-a-2-2"),
                pair("NotificationScope", "device-notices"));
            var deletion = scoped("id1", "x", null, null, "seq-a", "2", 2);
            if (later) {
                deliver(task, 2, deletion, lost);
                deliver(task, 3, scoped("id1", "y", null, null, "seq-a", "3", 3), other);
            } else {
                deliver(task, 3, deletion, other, lost);
            }
            int before = published.size();
            deliver(task, 4, scoped("id1", "gate", null, "0", "seq-a", "4", 4));
            assertEquals(unrelated ? "UNKNOWN" : "ACTIVE", events.findEventById(b).orElseThrow().status());
            assertEquals(before + (unrelated ? 1 : 0), published.size());
            assertEquals(3, count("tb_event_signal"));
            assertEquals(unrelated ? 0 : 1, diagnostics.count(DeviceEventDiagnosticCode.DEDUP_FACT_CONFLICT));
        }
    }

    @Test
    void transferOfFencedEvidenceWaitsForTheObservationToCommit() {
        var traced = spy(events);
        var failures = new AtomicLong();
        var retry = new DeviceEventManager(traced, registry,
            new DeviceEventStateMachine(codec), codec, time, diagnostics,
            e -> published.add((DeviceEventCommittedAppEvent) e),
            local, 3, 1, delay -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals(3, published.size());
                assertEquals(2, count("tb_event_signal"));
            });
        observations = new OnvifObservationService(gate, ownership, retry, codec, time, diagnostics);
        try (var task = loop()) {
            task.cycle();
            deliver(task, 1, scoped("on1-seq", "gate", "B", "1", "seq-a", "1", 1),
                scoped("on1-seq", "other", "X", "1", "seq-a", "1", 1));
            var b = events.findEventById(published.get(0).eventId()).orElseThrow();
            deliver(task, 3, scoped("on1-seq", "other", null, null, "seq-a", "3", 3),
                scoped("on1-seq", "gate", "B", "0", "seq-a", "3", 3));
            doAnswer(invocation -> {
                Object changed = invocation.callRealMethod();
                assertEquals(1, changed);
                assertEquals(2, events.findEventById(b.eventId()).orElseThrow().revision());
                return failures.getAndIncrement() == 0 ? 0 : changed;
            }).when(traced).updateEventConditional(eq(b.sourceId()),
                eq(b.eventId()), eq("ACTIVE"),
                eq(1L), any());
            deliver(task, 4, scoped("on1-seq", "gate", "B", "1", "seq-a", "2", 2));
            assertEquals(2, failures.get());
            assertEquals(4, published.size());
            deliver(task, 5, scoped("on1-seq", "gate", null, "0", "seq-a", "5", 5));
            var interrupted = events.findEventById(b.eventId()).orElseThrow();
            assertEquals("UNKNOWN", interrupted.status());
            assertEquals(3, interrupted.revision());
            assertNull(interrupted.endedAt());
            assertEquals(3, count("tb_event_signal"));
            assertEquals(5, published.size());
        }
    }

    @Test
    void staleUnrelatedAndMalformedTailItemsCannotProveALostRecovery() {
        try (var task = loop()) {
            task.cycle();
            String time = START.plusSeconds(2).toString();
            var deleted = cell("gate", null, "Deleted", null, "2", "seq-a", null);
            var initial = new ArrayList<OnvifPullPoint.Notice>();
            initial.add(change("1", "1", "A"));
            var resync = new ArrayList<OnvifPullPoint.Notice>();
            for (String rule : List.of("stale", "unrelated", "invalid", "future", "observed", "absent")) {
                initial.add(cell(rule, START.toString(), "Changed", "1", "1", "seq-a", "B"));
                resync.add(cell(rule, START.plusSeconds(3).toString(), "Initialized", "0", "3", "seq-a", null));
            }
            initial.add(deleted);
            initial.add(cell("stale", time, "Changed", "0", "1", "seq-a", "B"));
            initial.add(cell("unrelated", time, "Changed", "0", "2", "seq-a", "C"));
            initial.add(cell("invalid", time, "Changed", "0", "bad", "seq-a", "B"));
            initial.add(cell("future", time, "Changed", "0", "4", "seq-a", "B"));
            initial.add(cell("observed", time, "Changed", "0", "2", "seq-a", "B"));
            transport.batch = new Batch(lifetime(50), initial, List.of());
            task.cycle();
            resync.add(0, cell("observed", time, "Changed", "1", "2", "seq-a", "B"));
            transport.batch = new Batch(lifetime(49), resync, List.of());
            task.cycle();
            assertEquals(6, count("tb_event WHERE status='ACTIVE'"));
            assertEquals(1, count("tb_event WHERE status='UNKNOWN'"));
            assertEquals(0, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP'"));
            assertEquals(8, count("tb_event_signal"));
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='ACTIVE' AND subscription_epoch=2"));
        }
    }

    @Test
    void disablingHundredsOfLiveSourcesMustDrainMoreThanEightBatches() {
        var task = loop();
        task.cycle();
        for (int offset = 0; offset < 257; offset += 32) {
            var notices = java.util.stream.IntStream.range(offset, Math.min(offset + 32, 257))
                .mapToObj(i -> cell("rule-" + i, START.toString(), "Changed", "1", "1", "seq-a", "A"))
                .toList();
            transport.batch = new Batch(lifetime(50), notices, List.of());
            task.cycle();
        }
        assertEquals(257, count("tb_event WHERE status='ACTIVE'"));
        task.close();
        assertEquals(257, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
        assertEquals(257, count("tb_event_source_state WHERE continuity='GAP' AND capture_epoch=2"));
        assertEquals(257, count("tb_event_signal"));
        assertEquals(514, published.size());
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        assertEquals(1, transport.releases);
    }

    @Test
    void renewalWithRegressingDeviceClockCannotExtendTheObservationWindow() {
        var task = loop();
        task.cycle();
        task.cycle();
        elapse(33);
        transport.renewed = new Lifetime(START.minusSeconds(90).toString(), START.plusSeconds(20).toString());
        transport.batch = new Batch(lifetime(60), List.of(change("2", "false", "A")), List.of());
        task.cycle();
        assertEquals(Phase.BACKOFF, task.health().phase());
        assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND ended_at IS NULL"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, transport.releases);
        task.close();
    }

    @Test
    void explicitDisableAndUnsubscribeFailureDoNotLeaveALiveOwner() {
        var task = loop();
        task.cycle();
        task.cycle();
        transport.broken = "release";
        task.close();
        task.close();
        task.cycle();
        assertEquals(Phase.STOPPED, task.health().phase());
        assertEquals(1, transport.releases);
        assertEquals(1, count("tb_event WHERE status='UNKNOWN'"));
        assertEquals(1, count("tb_event_source_state WHERE gap_reason='OBSERVATION_GAP'"));
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        assertFalse(diagnostics.recentRecords().isEmpty());
        assertFalse(diagnostics.recentRecords().toString().contains("DO-NOT-EXPOSE"));
    }
}
