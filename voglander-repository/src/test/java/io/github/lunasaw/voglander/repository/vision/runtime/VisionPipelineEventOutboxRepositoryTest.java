package io.github.lunasaw.voglander.repository.vision.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteDataSource;

class VisionPipelineEventOutboxRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-12-29T07:00:00Z");
    private JdbcTemplate jdbc;
    private VisionPipelineEventOutboxRepository repository;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("outbox.sqlite"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.62-vision-outbox-delivery.sql"))
            .execute(source);
        jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO tb_vision_pipeline_outbox_delivery(event_cursor, update_time) VALUES(1,?)",
            "2026-12-29T07:00");
        repository = new VisionPipelineEventOutboxRepository(jdbc);
    }

    @Test
    void failedDeliveryBecomesDeadLetterAndCanBeManuallyRetried() {
        assertEquals(1, repository.recordFailure(1, "sink timeout", NOW, 1));
        assertTrue(repository.due(NOW, 10).isEmpty());
        assertEquals(0, repository.recordFailure(1, "late error", NOW, 3));
        assertEquals(1, repository.retryDeadLetter(1, NOW.plusSeconds(1)));
        var pending = repository.due(NOW.plusSeconds(1), 10).get(0);
        assertEquals("PENDING", pending.status());
        assertEquals(0, pending.attemptCount());
        assertEquals(0, repository.retryDeadLetter(1, NOW));
    }

    @Test
    void onlyStoresSafeCodesAndBacksOffByAttemptAcrossDifferentCursors() {
        jdbc.update("INSERT INTO tb_vision_pipeline_outbox_delivery(event_cursor, update_time) VALUES(8,?)",
            "2026-12-29T07:00");
        for (long cursor : new long[] {1, 8}) {
            assertEquals(1, repository.recordFailure(cursor, "secret /private/claim-token", NOW, 4));
        }
        assertEquals(2, jdbc.queryForObject("""
            SELECT count(*) FROM tb_vision_pipeline_outbox_delivery WHERE last_error='VISION_EVENT_OUTBOX_FAILED'
            """, Integer.class));
        assertTrue(repository.due(NOW.plusMillis(999), 2).isEmpty());
        var first = repository.due(NOW.plusSeconds(1), 2);
        assertEquals(2, first.size());
        assertEquals(first.get(0).nextRetryAt(), first.get(1).nextRetryAt());
        assertEquals(1, repository.recordFailure(1, "late", NOW.plusSeconds(1), 4));
        assertEquals(1, repository.due(NOW.plusMillis(2999), 2).size());
        assertEquals(2, repository.due(NOW.plusSeconds(3), 2).size());
    }

    @Test
    void twoWorkersRaceForOneCursorAndOnlyTheCurrentOwnerCanSettle() throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        var deadline = NOW.plusSeconds(30);
        try {
            Callable<Boolean> compete = () -> {
                var worker = new VisionPipelineEventOutboxRepository(jdbc);
                var row = worker.due(NOW, 1).get(0);
                barrier.await(5, TimeUnit.SECONDS);
                return worker.claim(row.eventCursor(), row.attemptCount(), NOW, deadline);
            };
            var first = pool.submit(compete);
            var second = pool.submit(compete);
            assertTrue(first.get(10, TimeUnit.SECONDS) ^ second.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals(0, repository.recordFailure(1, "late failure", NOW, 3));
        assertTrue(repository.due(deadline.minusMillis(1), 1).isEmpty());
        assertFalse(repository.claim(1, 1, deadline.minusMillis(1), deadline.plusSeconds(30)));
        assertFalse(repository.finish(1, 1, deadline, deadline, true, 3));
        assertEquals(1, repository.due(deadline, 1).get(0).attemptCount());
        var replacement = deadline.plusSeconds(30);
        assertTrue(repository.claim(1, 1, deadline, replacement));
        assertFalse(repository.finish(1, 1, deadline, NOW, true, 3));
        assertFalse(repository.finish(1, 1, deadline, NOW, false, 1));
        assertFalse(repository.finish(1, 2, replacement.plusSeconds(1), deadline, true, 3));
        assertTrue(repository.finish(1, 2, replacement, deadline, true, 3));
        assertFalse(repository.finish(1, 2, replacement, deadline, false, 3));
        assertEquals(0, repository.recordFailure(1, "late", deadline, 1));
        assertEquals("DELIVERED", jdbc.queryForObject("SELECT status FROM tb_vision_pipeline_outbox_delivery", String.class));
    }

    @Test
    void rejectsUnboundedScansAndCapsExponentialDelay() {
        assertThrows(IllegalArgumentException.class, () -> repository.due(NOW, 0));
        assertThrows(IllegalArgumentException.class, () -> repository.due(NOW, 1001));
        jdbc.update("UPDATE tb_vision_pipeline_outbox_delivery SET attempt_count=12 WHERE event_cursor=1");
        assertTrue(repository.claim(1, 12, NOW, NOW.plusSeconds(30)));
        assertTrue(repository.finish(1, 13, NOW.plusSeconds(30), NOW, false, 20));
        assertTrue(repository.due(NOW.plusSeconds(299), 1).isEmpty());
        assertEquals(13, repository.due(NOW.plusSeconds(300), 1).get(0).attemptCount());
    }
}
