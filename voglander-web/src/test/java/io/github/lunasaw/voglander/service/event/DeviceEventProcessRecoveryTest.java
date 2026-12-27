package io.github.lunasaw.voglander.service.event;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.gbproxy.server.api.ingress.GbAlarmReceipt;
import io.github.lunasaw.gbproxy.server.api.ingress.GbRegistrationSession;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult.Status;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ScopeMode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler.Gb28181MotionSignalNormalizer;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler.GbRegistrationBindings;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.event.InboundEventDispatcher;
import io.github.lunasaw.voglander.manager.event.OnvifSubscriptionManager;
import io.github.lunasaw.voglander.manager.event.ProtocolEventHandler;
import io.github.lunasaw.voglander.manager.event.ShardDispatcher;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventRow;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventSubscriptionLeaseStore;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import jakarta.xml.bind.JAXBContext;

/** E11/E28. Only the forked writer exits abruptly. The test JVM owns the database and reads every boundary. */
class DeviceEventProcessRecoveryTest extends OnvifCollectionFixture {
    private static final String GB_DEVICE = "34020000001110000001";
    private static final String GB_CHANNEL = "34020000001320000009";
    private static final String PUBLICATIONS = "published.txt";
    private static final AuthorizedScope SITE = new AuthorizedScope(ScopeMode.ALL_IN_SITE, "site", null, null, null, null);
    private Path directory;

    private enum Step {
        PENDING(71), BEFORE_COMMIT(72), BEFORE_PUBLISH(73), PENDING_RECOVERY(74),
        AFTER_PUBLISH(75), GAP_PUBLISHED(76), REPLAY(0);

        final int exitCode;

        Step(int exitCode) {
            this.exitCode = exitCode;
        }

        boolean lostFirstInput() {
            return this == PENDING || this == BEFORE_COMMIT;
        }
    }

    @Override
    @BeforeEach
    protected void init(@TempDir Path dir) {
        super.init(dir);
        directory = dir;
    }

    @ParameterizedTest
    @EnumSource(value = Step.class, names = {"PENDING", "BEFORE_COMMIT", "BEFORE_PUBLISH"})
    void gbAlarmSurvivesOnlyAfterCommitAndReplayNeverPublishesAgain(Step step) throws Exception {
        registry.syncDeviceRegistration("GB28181", GB_DEVICE, "recorder", ZoneOffset.UTC);
        registry.syncChannelRegistration("GB28181", GB_DEVICE, GB_CHANNEL, "input");
        var alarm = crashAndRedeliver("GB28181", step, "OCCURRED");
        assertEquals("INSTANT", alarm.eventMode());
        assertEquals("2026-12-26T09:00:01.123456789Z", alarm.occurredAt());
        var source = events.findSourceById(alarm.sourceId()).orElseThrow();
        var proof = db.queryForMap("SELECT * FROM tb_event_signal");

        runChild("GB28181", Step.REPLAY, 120);
        assertEquals(alarm, onlyEvent("OCCURRED", 1, 1));
        assertEquals(source, events.findSourceById(alarm.sourceId()).orElseThrow());
        assertEquals(proof, db.queryForMap("SELECT * FROM tb_event_signal"));
        assertEquals(created(step, alarm), publications());
    }

    @ParameterizedTest
    @EnumSource(value = Step.class, names = {"PENDING", "BEFORE_COMMIT", "BEFORE_PUBLISH", "PENDING_RECOVERY"})
    void expiredCollectorIsFencedAndOldActivationCannotReopenAnEndedEvent(Step step) throws Exception {
        var active = crashAndRedeliver("ONVIF", step, "ACTIVE");
        assertEquals("DURATION", active.eventMode());
        var proof = db.queryForMap("SELECT * FROM tb_event_signal");
        var old = new EventSubscriptionLeaseStore(db, now::get).lock("site", device.registrationId()).orElseThrow();
        assertEquals("ACTIVE", old.state().name());
        assertEquals(step.lostFirstInput() ? 2 : 1, old.generation());
        now.set(old.expiresAt().minusMillis(1));
        assertTrue(ownership.claim(device, target.digest(codec), Duration.ofSeconds(60)).isEmpty());

        // Lose the next owner during the drain, after UNKNOWN committed but before it could activate.
        if (step == Step.PENDING_RECOVERY) {
            runChild("ONVIF", Step.GAP_PUBLISHED, 60);
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='GAPPING' AND subscription_epoch=2"));
            assertEquals(active.eventId(), onlyEvent("UNKNOWN", 2, 1).eventId());
            assertEquals(1, count("tb_event_source_state WHERE continuity='GAP' AND capture_epoch=2"));
        }
        runChild("ONVIF", Step.REPLAY, 120);
        var unknown = onlyEvent("UNKNOWN", 2, 1);
        assertEquals(active.eventId(), unknown.eventId());
        assertNull(unknown.activeSlot());
        var gap = events.findSourceById(active.sourceId()).orElseThrow();
        assertEquals("GAP", gap.continuity());
        assertEquals("SUBSCRIPTION_LOST", gap.gapReason());
        assertEquals(2, gap.captureEpoch());
        assertNull(gap.baselineActive());
        assertEquals(proof, db.queryForMap("SELECT * FROM tb_event_signal"));
        String updates = created(step, active) + "event.updated " + active.eventId() + ":2\n";
        assertEquals(updates, publications());

        now.set(START.plusSeconds(180));
        start();
        assertTrue(permit.generation() > old.generation());
        assertNotEquals(old.holderNodeId(), permit.holderNodeId());
        var recovery = change("2", "false", "A");
        var stale = send(old, recovery);
        assertEquals(Status.REJECTED, stale.status());
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, stale.diagnosticCode());
        assertEquals(unknown, onlyEvent("UNKNOWN", 2, 1));
        assertEquals(gap, events.findSourceById(active.sourceId()).orElseThrow());
        assertTrue(published.isEmpty());

        assertEquals(Status.ACCEPTED, send(recovery).status());
        var ended = onlyEvent("ENDED", 3, 2);
        assertEquals(active.eventId(), ended.eventId());
        var detail = writer.getAuthorizedEvent(ended.eventId(), SITE).orElseThrow();
        assertEquals(START.plusSeconds(2).toEpochMilli(), detail.endedTime());
        assertEquals(1000L, detail.durationMs());
        assertEquals(List.of(ended.eventId() + ":3"), published.stream().map(DeviceEventCommittedAppEvent::sseEventId).toList());
        stop();

        var proofs = db.queryForList("SELECT * FROM tb_event_signal ORDER BY signal_id");
        runChild("ONVIF", Step.REPLAY, 240);
        assertEquals(ended, onlyEvent("ENDED", 3, 2));
        assertEquals(proofs, db.queryForList("SELECT * FROM tb_event_signal ORDER BY signal_id"));
        assertEquals(updates, publications());
    }

    private EventRow crashAndRedeliver(String protocol, Step step, String status) throws Exception {
        Files.createFile(directory.resolve(PUBLICATIONS));
        runChild(protocol, step, 0);
        if (step.lostFirstInput()) {
            assertEquals("", publications());
            assertEquals(0, count("tb_event_source_state"));
            assertEquals(0, count("tb_event"));
            assertEquals(0, count("tb_event_signal"));
            // Only an explicit upstream retransmission can create the lost record.
            runChild(protocol, Step.AFTER_PUBLISH, 60);
        }
        var event = onlyEvent(status, 1, 1);
        assertEquals(protocol, event.protocol());
        long offset = "GB28181".equals(protocol) ? Duration.ofHours(9).toSeconds() : 0;
        assertEquals(START.plusSeconds(offset + (step.lostFirstInput() ? 62 : 2)), Instant.parse(event.receivedAt()));
        assertEquals(created(step, event), publications());
        return event;
    }

    private String created(Step step, EventRow event) {
        return step == Step.BEFORE_PUBLISH ? "" : "event.created " + event.eventId() + ":1\n";
    }

    private String publications() throws IOException {
        return Files.readString(directory.resolve(PUBLICATIONS));
    }

    private EventRow onlyEvent(String status, long revision, int signals) {
        assertEquals(1, count("tb_event_source_state"));
        assertEquals(1, count("tb_event"));
        assertEquals(signals, count("tb_event_signal"));
        String id = db.queryForObject("SELECT event_id FROM tb_event", String.class);
        var row = events.findEventById(id).orElseThrow();
        assertEquals(status, row.status());
        assertEquals(revision, row.revision());
        var detail = writer.getAuthorizedEvent(id, SITE).orElseThrow();
        assertEquals(status, detail.status());
        assertEquals(Long.toString(revision), detail.revision());
        if (!"ENDED".equals(status)) {
            assertNull(row.endedAt());
            assertNull(detail.endedTime());
            assertNull(detail.durationMs());
        }
        return row;
    }

    private void runChild(String protocol, Step step, int seconds) throws Exception {
        Path output = directory.resolve(step + "-" + seconds + ".log");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var builder = new ProcessBuilder(java, "-Xmx192m", "-Djava.io.tmpdir=" + directory, "-Duser.home=" + directory,
            "-Dspring.data.redis.port=0", "-cp", classPath, Child.class.getName(), protocol, step.name(),
            Integer.toString(seconds), Long.toString(ProcessHandle.current().pid()))
            .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().clear();
        Process child = builder.start();
        try {
            assertTrue(child.waitFor(25, TimeUnit.SECONDS), () -> protocol + " " + step + " timed out");
            assertEquals(step.exitCode, child.exitValue(), protocol + " " + step + "\n" + Files.readString(output));
            assertEquals("ok", db.queryForObject("PRAGMA integrity_check", String.class));
            assertTrue(db.queryForList("PRAGMA foreign_key_check").isEmpty());
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    private static final class Child extends OnvifCollectionFixture {
        private final Step step;

        public static void main(String[] args) throws Exception {
            assertEquals(Long.parseLong(args[3]), ProcessHandle.current().parent().orElseThrow().pid());
            Path directory = Path.of("").toRealPath();
            assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toRealPath(), directory);
            assertTrue(Files.isRegularFile(directory.resolve("events.db")));
            assertTrue(Files.isRegularFile(directory.resolve(PUBLICATIONS)));
            var child = new Child(directory, Step.valueOf(args[1]), Integer.parseInt(args[2]));
            switch (args[0]) {
                case "GB28181" -> child.alarm();
                case "ONVIF" -> child.collect();
                default -> fail("unexpected protocol");
            }
            assertEquals(Step.REPLAY, child.step, "missed requested crash boundary");
        }

        private Child(Path directory, Step step, int seconds) {
            this.step = step;
            now.set(START.plusSeconds(seconds));
            url = "jdbc:sqlite:" + directory.resolve("events.db") + "?foreign_keys=on&busy_timeout=5000";
            db = new JdbcTemplate(new DriverManagerDataSource(url));
            var leases = new EventSubscriptionLeaseStore(db, now::get);
            registry = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(db),
                new EventPlatformProperties("site"), local, leases);
            events = new DeviceEventStore(db) {
                @Override
                public int insertSignal(EventSignalRow row) {
                    int inserted = super.insertSignal(row);
                    assertEquals(1, inserted);
                    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                    TransactionSynchronizationManager.registerSynchronization(new CommitProbe(row));
                    return inserted;
                }
            };
            writer = new DeviceEventManager(events, registry, new DeviceEventStateMachine(codec), codec, time,
                diagnostics, this::publish, local, 3, 1L, delay -> {});
            ownership = new OnvifSubscriptionManager(events, leases, registry, writer);
        }

        private void publish(Object value) {
            var event = assertInstanceOf(DeviceEventCommittedAppEvent.class, value);
            try {
                Files.writeString(Path.of(PUBLICATIONS), event.sseTopic() + " " + event.sseEventId() + "\n",
                    StandardOpenOption.APPEND);
                if (event.changeType() == DeviceEventCommittedAppEvent.ChangeType.UPDATED) {
                    assertEquals(2L, event.revision());
                    crashAt(Step.GAP_PUBLISHED);
                }
            } catch (IOException failure) {
                throw new AssertionError(failure);
            }
        }

        private void crashAt(Step reached) {
            if (step == reached) {
                // No finally, shutdown hook, release or transaction rollback may run in this process.
                Runtime.getRuntime().halt(reached.exitCode);
            }
        }

        /** Registered inside the real signal write, ahead of the manager's afterCommit publisher. */
        private final class CommitProbe implements TransactionSynchronization {
            private final DeviceEventStore.EventSignalRow signal;
            private final JdbcTemplate external = new JdbcTemplate(new DriverManagerDataSource(url));

            private CommitProbe(DeviceEventStore.EventSignalRow signal) {
                this.signal = signal;
            }

            @Override public int getOrder() { return HIGHEST_PRECEDENCE; }

            private int visible(JdbcTemplate reader) {
                return reader.queryForObject("""
                    SELECT count(*) FROM tb_event_source_state s
                      JOIN tb_event e ON e.source_id=s.source_id
                      JOIN tb_event_signal p ON p.source_id=s.source_id AND p.event_id=e.event_id
                     WHERE p.signal_id=? AND e.event_id=? AND e.revision=p.event_revision AND p.outcome='CREATED'
                    """, Integer.class, signal.signalId(), signal.eventId());
            }

            @Override
            public void beforeCommit(boolean readOnly) {
                assertFalse(readOnly);
                assertEquals(1, visible(db));
                assertEquals(0, visible(external));
                crashAt(Step.BEFORE_COMMIT);
            }

            @Override
            public void afterCommit() {
                assertEquals(1, visible(external));
                crashAt(Step.BEFORE_PUBLISH);
            }
        }

        private void alarm() throws Exception {
            // alarm.xml was captured at 17:00:01.123456789+08:00. Each retransmission gets a new binding.
            now.set(now.get().plus(Duration.ofHours(9)));
            var session = new Registration(now.get().plusSeconds(1));
            new GbRegistrationBindings(registry).registered(new DeviceEvent("gb28181", "Lifecycle", "Register",
                GB_DEVICE, null, session.receivedAt().toEpochMilli(), Map.of(), "node", new GbRegistrationBindings.Registration(session)));
            DeviceAlarmNotify data;
            try (var input = Child.class.getResourceAsStream("/protocol/device-event/v1/gb28181/alarm.xml")) {
                data = (DeviceAlarmNotify) JAXBContext.newInstance(DeviceAlarmNotify.class).createUnmarshaller().unmarshal(input);
            }
            assertEquals(GB_CHANNEL, data.getDeviceId());
            var received = now.get().plusSeconds(2);
            var receipt = new GbAlarmReceipt(received, session, data.getDeviceId(), data.getSn(), data.getAlarmMethod(),
                data.getInfo().getAlarmType(), data.getAlarmTime(), data.getAlarmPriority(), session.lookup.apply(GB_CHANNEL));
            var alarm = new DeviceEvent("gb28181", "Notify", "Alarm", GB_CHANNEL, null, received.toEpochMilli(),
                Map.of(), "node", new GbRegistrationBindings.Alarm(receipt));
            var channel = new DeviceChannelDTO();
            channel.setChannelId(GB_CHANNEL);
            channel.setDeviceId(GB_DEVICE);
            var channels = new DeviceChannelManager() {
                @Override public List<DeviceChannelDTO> listByChannelId(String id) { return List.of(channel); }
                @Override public DeviceChannelDTO getDtoByDeviceId(String owner, String id) { return channel; }
            };
            var normalizer = new Gb28181MotionSignalNormalizer(registry, null, channels, time, diagnostics, local);
            assertNotNull(receipt.binding());
            var busy = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var delivered = new CompletableFuture<DeviceSignalIngestResult>();
            var handler = new ProtocolEventHandler() {
                @Override public String protocol() { return "gb28181"; }
                @Override public void handle(DeviceEvent event) {
                    try {
                        if ("Keepalive".equals(event.name())) {
                            busy.countDown();
                            assertTrue(release.await(10, TimeUnit.SECONDS));
                            return;
                        }
                        var signal = normalizer.normalize(event).orElseThrow();
                        delivered.complete(writer.ingestWhileCurrent(signal, session::isCurrent));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        delivered.completeExceptionally(interrupted);
                    } catch (RuntimeException | AssertionError failure) {
                        delivered.completeExceptionally(failure);
                    }
                }
            };
            var shard = new ShardDispatcher(1, new InboundEventDispatcher(List.of(handler)));
            try {
                if (step == Step.PENDING) {
                    shard.dispatch(new DeviceEvent("gb28181", "Notify", "Keepalive", GB_CHANNEL, null, 0, Map.of(), "node"));
                    assertTrue(busy.await(5, TimeUnit.SECONDS));
                }
                shard.dispatch(alarm);
                assertEquals(0, shard.rejectedAlarmCount());
                if (step == Step.PENDING) {
                    assertEquals(1, shard.getShardQueueSize(0));
                    assertFalse(delivered.isDone());
                    crashAt(Step.PENDING);
                }
                var result = delivered.get(10, TimeUnit.SECONDS);
                assertEquals(step == Step.REPLAY ? Status.DUPLICATE : Status.ACCEPTED, result.status(), result.reason());
                assertEquals(1L, result.eventRevision());
                assertEquals(db.queryForObject("SELECT event_id FROM tb_event", String.class), result.eventId());
                crashAt(Step.AFTER_PUBLISH);
            } finally {
                release.countDown();
                shard.shutdown();
            }
        }

        private static final class Registration implements GbRegistrationSession {
            private final UUID generation = UUID.randomUUID();
            private final Instant start;
            private Function<String, ?> lookup;
            private boolean current = true;

            Registration(Instant start) { this.start = start; }
            @Override public UUID generation() { return generation; }
            @Override public String senderId() { return GB_DEVICE; }
            @Override public Instant receivedAt() { return start; }
            @Override public Instant expiresAt() { return start.plusSeconds(3600); }
            @Override public boolean isCurrent() { return current; }
            @Override public void invalidate() { current = false; }
            @Override public boolean bind(Function<String, ?> binding) {
                assertNull(lookup);
                lookup = binding;
                return true;
            }
        }

        private void collect() {
            now.set(now.get().plusSeconds(2));
            device = registry.resolveCurrentEventSource("ONVIF", "onvif-one", null).orElseThrow();
            configure(target(rule("on1-seq"), null));
            var provider = new PullPoint();
            var collector = new OnvifSystemCollector(gate, ownership, observations, codec, diagnostics, provider,
                now::get, () -> 0L);
            try (var loop = collector.loop(target, () -> true)) {
                loop.cycle();
                assertEquals(OnvifSystemCollector.Phase.ACTIVE, loop.health().phase());
                assertEquals(0, loop.health().accepted());
                loop.cycle();
                assertEquals(1, provider.pulls);
                assertEquals(OnvifSystemCollector.Phase.ACTIVE, loop.health().phase());
                assertEquals(step == Step.REPLAY ? 1 : 0, loop.health().duplicates());
                assertEquals(step == Step.REPLAY ? 0 : 1, loop.health().accepted());
                assertEquals(0, loop.health().rejected());
                if (step == Step.PENDING_RECOVERY) {
                    loop.cycle();
                    fail("second pull should have stopped before delivering the recovery");
                }
                crashAt(Step.AFTER_PUBLISH);
            }
        }

        private final class PullPoint implements OnvifPullPoint {
            private int pulls;

            @Override public Session open(Target requested) {
                assertEquals(target, requested);
                var lifetime = new Lifetime(now.get().toString(), now.get().plusSeconds(120).toString());
                return new Session() {
                    @Override public DeviceEventGapReasonEnum interruption() { return null; }
                    @Override public int capabilities() { return target.topicMask(); }
                    @Override public Lifetime subscribe(Duration ttl) { return lifetime; }
                    @Override public void synchronize() {}
                    @Override public Lifetime renew(Duration ttl) { throw new AssertionError("unexpected renewal"); }
                    @Override public void close() {}
                    @Override public Batch pull(Duration wait, int limit) {
                        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                        Notice next = ++pulls == 1 ? change("1", "true", "A") : change("2", "false", "A");
                        return new Batch(lifetime, List.of(next), List.of());
                    }
                    @Override public String cameraName() {
                        // The collector has received the batch and is about to hand off this property.
                        assertTrue(pulls > 0);
                        crashAt(pulls == 1 ? Step.PENDING : Step.PENDING_RECOVERY);
                        return "camera";
                    }
                };
            }
        }
    }
}
