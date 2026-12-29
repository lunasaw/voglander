package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.sqlite.SQLiteDataSource;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventOutboxManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventOutboxManager.Event;
import io.github.lunasaw.voglander.repository.vision.runtime.VisionPipelineEventOutboxRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class VisionPipelineEventOutboxWorkerTest {
    private static final Instant NOW = Instant.parse("2026-12-29T07:00:00Z");
    private static final String COUNTER = "vision_pipeline_event_outbox_dead_letter_total";
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private JdbcTemplate jdbc;
    private VisionPipelineEventOutboxRepository repository;
    private VisionPipelineEventOutboxManager manager;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("worker.sqlite"));
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.27-vision-plugin-events.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.62-vision-outbox-delivery.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        repository = new VisionPipelineEventOutboxRepository(jdbc);
        manager = new VisionPipelineEventOutboxManager(repository);
        insert(1);
    }

    private void insert(long cursor) {
        String payload = """
            {"taskId":"task","transitionKey":"task:reporter:%d","imageAssetRef":"frame-%d",
             "transition":{"from":false,"to":true},"state":{"label":"有人"}}
            """.formatted(cursor, cursor);
        jdbc.update("""
            INSERT INTO tb_vision_plugin_event(event_cursor,site_key,task_id,execution_id,detector,event_id,
              accepted_attempt,accepted_at_ms,payload_sha256,canonical_payload)
            VALUES(?,'site','task','execution','reporter',?,1,?,?,?)
            """, cursor, "event-" + cursor, NOW.toEpochMilli(), VisionPipelineState.sha256(payload), payload);
        jdbc.update("INSERT INTO tb_vision_plugin_event_outbox VALUES(?,'site')", cursor);
        jdbc.update("INSERT INTO tb_vision_pipeline_outbox_delivery(event_cursor,update_time) VALUES(?,?)",
            cursor, "2026-12-29T07:00");
    }

    private VisionPipelineEventOutboxWorker at(long seconds, TrustedVisionEventSink sink) {
        return new VisionPipelineEventOutboxWorker(manager, sink, metrics,
            Clock.fixed(NOW.plusSeconds(seconds), ZoneOffset.UTC), 2, Duration.ofMillis(500));
    }

    private String state(int cursor) {
        return jdbc.queryForObject("""
            SELECT status || ':' || attempt_count FROM tb_vision_pipeline_outbox_delivery WHERE event_cursor=?
            """, String.class, cursor);
    }

    private String original() {
        return jdbc.queryForObject("""
            SELECT e.canonical_payload FROM tb_vision_plugin_event e JOIN tb_vision_plugin_event_outbox o
              ON e.event_cursor=o.event_cursor AND e.site_key=o.site_key WHERE e.event_cursor=1
            """, String.class);
    }

    @Test
    void noTrustedSinkLeavesPendingWithoutEvenClaiming() {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("append", VisionEventSink.noop());
        try (var worker = new VisionPipelineEventOutboxWorker(manager, beans.getBeanProvider(TrustedVisionEventSink.class),
            beans.getBeanProvider(MeterRegistry.class), 100)) {
            var registrar = new ScheduledTaskRegistrar();
            worker.configureTasks(registrar);
            assertTrue(registrar.getFixedDelayTaskList().isEmpty());
            worker.deliverBatch();
            assertEquals("PENDING:0", state(1));
        }
    }

    @Test
    void scheduledDispatchRunsOffThreadAndOnlyClaimsTheBoundedWindowAsNeeded() throws Exception {
        insert(2);
        insert(3);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var registrar = new ScheduledTaskRegistrar();
        try (var worker = new VisionPipelineEventOutboxWorker(manager, event -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
            return event.eventCursor() == 1;
        }, metrics, Clock.fixed(NOW, ZoneOffset.UTC), 2, Duration.ofSeconds(5))) {
            worker.configureTasks(registrar);
            assertEquals(1, registrar.getFixedDelayTaskList().size());
            var tick = registrar.getFixedDelayTaskList().get(0).getRunnable();
            var batch = worker.dispatch();
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                tick.run();
                assertEquals("PROCESSING:1", state(1));
                assertEquals("PENDING:0", state(2));
            } finally {
                release.countDown();
            }
            batch.get(5, TimeUnit.SECONDS);
            assertEquals(2, calls.get());
            assertEquals("DELIVERED:1", state(1));
            assertEquals("RETRY_WAIT:1", state(2));
            assertEquals("PENDING:0", state(3));
        }
    }

    @Test
    void timeoutAfterReceiptRetriesExactlyTheCommittedEventAndCancelsTheCall() throws Exception {
        var received = new ArrayList<Event>();
        var cancelled = new CountDownLatch(1);
        String canonical = original();
        try (var worker = at(0, event -> {
            received.add(event);
            try {
                new CountDownLatch(1).await();
            } finally {
                cancelled.countDown();
            }
            return true;
        })) {
            worker.deliverBatch();
            assertTrue(cancelled.await(3, TimeUnit.SECONDS));
            assertEquals("RETRY_WAIT:1", state(1));
        }
        try (var retry = at(1, received::add)) {
            retry.deliverBatch();
            retry.deliverBatch();
        }
        assertEquals("DELIVERED:2", state(1));
        assertEquals(2, received.size());
        assertEquals(received.get(0), received.get(1));
        var event = received.get(1);
        assertEquals("task:reporter:1", event.transitionKey());
        assertEquals("frame-1", event.imageAssetRef());
        assertEquals("site", event.siteKey());
        assertEquals("event-1", event.eventId());
        assertEquals(canonical, event.canonicalPayload());
        assertEquals(canonical, original());
        assertNull(jdbc.queryForObject("SELECT last_error FROM tb_vision_pipeline_outbox_delivery", String.class));
    }

    @Test
    void lateAdapterIgnoringCancellationCannotPreventRetryOrOverwriteSuccess() throws Exception {
        var time = new AtomicReference<>(NOW);
        var clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
            @Override public Instant instant() { return time.get(); }
        };
        var received = new CopyOnWriteArrayList<Event>();
        var cancelled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        try (var worker = new VisionPipelineEventOutboxWorker(manager, event -> {
            received.add(event);
            if (received.size() > 1) return true;
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignoredByAdapter) {
                cancelled.countDown();
                release.await(5, TimeUnit.SECONDS);
            } finally {
                exited.countDown();
            }
            return false;
        }, metrics, clock, 1, Duration.ofMillis(500))) {
            try {
                worker.dispatch().get(5, TimeUnit.SECONDS);
                assertTrue(cancelled.await(3, TimeUnit.SECONDS));
                assertEquals("RETRY_WAIT:1", state(1));
                time.set(NOW.plusSeconds(1));
                worker.dispatch().get(5, TimeUnit.SECONDS);
                assertEquals("DELIVERED:2", state(1));
                assertEquals(1, exited.getCount());
            } finally {
                release.countDown();
            }
            assertTrue(exited.await(3, TimeUnit.SECONDS));
        }
        assertEquals(2, received.size());
        assertEquals(received.get(0), received.get(1));
        assertEquals("DELIVERED:2", state(1));
    }

    @Test
    void exceptionIsSanitizedAndDeadLetterAlertsOnceBeforeManualReplay() {
        var history = new ArrayList<Event>();
        TrustedVisionEventSink failed = event -> {
            history.add(event);
            throw new IllegalStateException("secret /private/claim-token");
        };
        String canonical = original();
        for (int second : new int[] {0, 1, 2, 3, 4}) {
            try (var worker = at(second, failed)) {
                worker.deliverBatch();
            }
            assertEquals(second < 3 ? "VISION_EVENT_OUTBOX_FAILED" : "VISION_EVENT_OUTBOX_DEAD_LETTER",
                jdbc.queryForObject("SELECT last_error FROM tb_vision_pipeline_outbox_delivery", String.class));
        }
        assertEquals("DEAD_LETTER:3", state(1));
        assertEquals(1, metrics.get(COUNTER).counter().count());
        assertEquals(3, history.size());
        assertEquals(canonical, original());
        try (var worker = at(5, history::add)) {
            assertTrue(worker.retryDeadLetter(1));
            assertFalse(worker.retryDeadLetter(1));
            assertEquals("PENDING:0", state(1));
            worker.deliverBatch();
            assertFalse(worker.retryDeadLetter(1));
        }
        assertEquals("DELIVERED:1", state(1));
        assertEquals(4, history.size());
        assertEquals(1, history.stream().distinct().count());
        assertEquals(canonical, original());
    }

    @Test
    void exhaustedCrashedOwnerGoesToDeadLetterWithoutAnExtraSend() {
        jdbc.update("UPDATE tb_vision_pipeline_outbox_delivery SET attempt_count=2 WHERE event_cursor=1");
        assertTrue(repository.claim(1, 2, NOW, NOW.plusSeconds(30)));
        var sent = new AtomicBoolean();
        try (var worker = at(30, event -> sent.compareAndSet(false, true))) {
            worker.deliverBatch();
            worker.deliverBatch();
        }
        assertFalse(sent.get());
        assertEquals("DEAD_LETTER:3", state(1));
        assertEquals(1, metrics.get(COUNTER).counter().count());
    }

    @Test
    void mismatchedSiteAndChangedPayloadAreNeverDeliveredAndDoNotHideLaterEvents() {
        insert(2);
        insert(3);
        jdbc.update("UPDATE tb_vision_plugin_event SET canonical_payload=? WHERE event_cursor=2", original());
        jdbc.update("UPDATE tb_vision_plugin_event_outbox SET site_key='other' WHERE event_cursor=1");
        var received = new ArrayList<Event>();
        try (var worker = at(0, received::add)) {
            worker.deliverBatch();
            worker.deliverBatch();
        }
        assertEquals("RETRY_WAIT:1", state(1));
        assertEquals("RETRY_WAIT:1", state(2));
        assertEquals(List.of(3L), received.stream().map(Event::eventCursor).toList());
    }
}
