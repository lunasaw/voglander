package io.github.lunasaw.voglander.service.event;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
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
        public boolean confirmedOffline(Target target) {
            return offline;
        }

        @Override
        public Session open(Target requested) throws IOException {
            assertEquals(target, requested);
            call("open");
            return new Session() {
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
