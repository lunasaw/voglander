package io.github.lunasaw.voglander.repository.vision.runtime;

import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

class VisionPipelineEventOutboxRepositoryTest {
    @Test
    void failedDeliveryBecomesDeadLetterAndCanBeManuallyRetried() throws Exception {
        var source = new SQLiteDataSource();
        var db = Files.createTempFile("vision-outbox-", ".sqlite");
        source.setUrl("jdbc:sqlite:" + db);
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE tb_vision_pipeline_outbox_delivery(
              event_cursor INTEGER PRIMARY KEY, status TEXT NOT NULL, attempt_count INTEGER NOT NULL,
              next_retry_at TEXT, last_error TEXT, update_time TEXT NOT NULL)
            """);
        jdbc.update("INSERT INTO tb_vision_pipeline_outbox_delivery VALUES(1,'PENDING',0,NULL,NULL,'2026-12-29T07:00')");
        var repository = new VisionPipelineEventOutboxRepository(jdbc);
        var now = Instant.parse("2026-12-29T07:00:00Z");
        assertEquals(1, repository.recordFailure(1, "sink timeout", now, 1));
        var dead = repository.due(now, 10);
        assertTrue(dead.isEmpty());
        assertEquals(1, repository.retryDeadLetter(1, now.plusSeconds(1)));
        assertEquals("PENDING", repository.due(now.plusSeconds(1), 10).get(0).status());
        assertEquals(0, repository.retryDeadLetter(1, now));
        Files.deleteIfExists(db);
    }
}
