package io.github.lunasaw.voglander.repository.vision.runtime;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

/** Delivery state for the existing tb_vision_plugin_event_outbox cursor rows. */
@Repository
@ConditionalOnExpression("${voglander.vision-runtime.enabled:false} || ${voglander.vision.enabled:false}")
public class VisionPipelineEventOutboxRepository {
    private final JdbcTemplate jdbc;

    public VisionPipelineEventOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Delivery(long eventCursor, String status, int attemptCount, String nextRetryAt, String lastError) { }

    public int recordFailure(long eventCursor, String error, Instant now, int maxAttempts) {
        if (eventCursor < 1 || now == null || maxAttempts < 1) throw new IllegalArgumentException("invalid outbox failure");
        int changed = jdbc.update("""
            UPDATE tb_vision_pipeline_outbox_delivery
            SET attempt_count=attempt_count+1,
                status=CASE WHEN attempt_count+1 >= ? THEN 'DEAD_LETTER' ELSE 'RETRY_WAIT' END,
                next_retry_at=CASE WHEN attempt_count+1 >= ? THEN NULL ELSE ? END,
                last_error=?, update_time=? WHERE event_cursor=?
            """, maxAttempts, maxAttempts, localTime(now.plusSeconds(backoffSeconds(eventCursor))),
            safeError(error), localTime(now), eventCursor);
        return changed;
    }

    /** Makes a dead letter eligible for delivery again while preserving its event cursor and payload. */
    public int retryDeadLetter(long eventCursor, Instant now) {
        return jdbc.update("""
            UPDATE tb_vision_pipeline_outbox_delivery SET status='PENDING', attempt_count=0,
              next_retry_at=NULL, last_error=NULL, update_time=?
            WHERE event_cursor=? AND status='DEAD_LETTER'
            """, localTime(now), eventCursor);
    }

    public List<Delivery> due(Instant now, int limit) {
        if (now == null || limit < 1 || limit > 1000) throw new IllegalArgumentException("invalid outbox window");
        return jdbc.query("""
            SELECT event_cursor,status,attempt_count,next_retry_at,last_error
            FROM tb_vision_pipeline_outbox_delivery
            WHERE status='PENDING' OR (status='RETRY_WAIT' AND next_retry_at<=?)
            ORDER BY event_cursor LIMIT ?
            """, (rs, i) -> new Delivery(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5)),
            localTime(now), limit);
    }

    private static long backoffSeconds(long cursor) {
        return Math.min(300, 1L << (int) Math.min(8, Math.max(0, cursor % 9)));
    }

    private static String safeError(String error) {
        if (error == null || error.isBlank()) return "OUTBOX_DELIVERY_FAILED";
        return error.length() > 512 ? error.substring(0, 512) : error;
    }

    private static String localTime(Instant value) {
        return value.atZone(ZoneId.systemDefault()).toLocalDateTime().toString();
    }
}
