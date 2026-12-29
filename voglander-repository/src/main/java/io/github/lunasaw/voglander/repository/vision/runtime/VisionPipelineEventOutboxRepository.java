package io.github.lunasaw.voglander.repository.vision.runtime;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;

/** Only the delivery sidecar changes. The event and the site-scoped replay cursor are immutable. */
@Repository
@ConditionalOnExpression("${voglander.vision-runtime.enabled:false} || ${voglander.vision.enabled:false}")
public class VisionPipelineEventOutboxRepository {
    private static final String FAILED = VisionStableErrorCode.VISION_EVENT_OUTBOX_FAILED.name();
    private static final String DEAD = VisionStableErrorCode.VISION_EVENT_OUTBOX_DEAD_LETTER.name();
    private static final String DUE = """
        (status='PENDING' OR (status IN ('RETRY_WAIT','PROCESSING') AND next_retry_at<=?))
        """;
    private final JdbcTemplate jdbc;

    public VisionPipelineEventOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Delivery(long eventCursor, String status, int attemptCount, String nextRetryAt, String lastError) { }

    public record Event(String siteKey, String taskId, String nodeId, String eventId, String digest, String payload) { }

    public List<Delivery> due(Instant now, int limit) {
        if (now == null || limit < 1 || limit > 1000) throw new IllegalArgumentException("invalid outbox window");
        return jdbc.query("""
            SELECT event_cursor,status,attempt_count,next_retry_at,last_error
            FROM tb_vision_pipeline_outbox_delivery WHERE
            """ + DUE + " ORDER BY event_cursor LIMIT ?",
            (rs, i) -> new Delivery(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5)),
            localTime(now), limit);
    }

    /** During PROCESSING next_retry_at is the lease deadline. Charge the attempt even if the owner crashes. */
    public boolean claim(long cursor, int previousAttempts, Instant now, Instant until) {
        if (previousAttempts < 0 || !until.isAfter(now)) throw new IllegalArgumentException("invalid outbox claim");
        return jdbc.update("""
            UPDATE tb_vision_pipeline_outbox_delivery
            SET status='PROCESSING', attempt_count=attempt_count+1, next_retry_at=?, last_error=NULL, update_time=?
            WHERE event_cursor=? AND attempt_count=? AND
            """ + DUE, deadline(until), localTime(now), cursor, previousAttempts, localTime(now)) == 1;
    }

    public Event event(long cursor) {
        return jdbc.query("""
            SELECT e.site_key,e.task_id,e.detector,e.event_id,e.payload_sha256,e.canonical_payload
            FROM tb_vision_plugin_event_outbox o
            JOIN tb_vision_plugin_event e ON e.event_cursor=o.event_cursor AND e.site_key=o.site_key
            WHERE o.event_cursor=?
            """, (rs, i) -> new Event(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6)), cursor).stream().findFirst().orElse(null);
    }

    /** Settle only the live attempt, including when an earlier worker returns after takeover. */
    public boolean finish(long cursor, int attempt, Instant until, Instant now, boolean delivered, int maxAttempts) {
        boolean dead = !delivered && attempt >= maxAttempts;
        String status = delivered ? "DELIVERED" : dead ? "DEAD_LETTER" : "RETRY_WAIT";
        LocalDateTime retry = delivered || dead ? null : deadline(now.plusSeconds(backoffSeconds(attempt)));
        return jdbc.update("""
            UPDATE tb_vision_pipeline_outbox_delivery
            SET status=?, next_retry_at=?, last_error=?, update_time=?
            WHERE event_cursor=? AND status='PROCESSING' AND attempt_count=? AND next_retry_at=? AND next_retry_at>?
            """, status, retry, delivered ? null : dead ? DEAD : FAILED, localTime(now),
            cursor, attempt, deadline(until), localTime(now)) == 1;
    }

    /** A crash on the final attempt must not allow an extra send. */
    public boolean exhaust(long cursor, int attempts, Instant now) {
        return jdbc.update("""
            UPDATE tb_vision_pipeline_outbox_delivery
            SET status='DEAD_LETTER', next_retry_at=NULL, last_error=?, update_time=?
            WHERE event_cursor=? AND attempt_count=? AND
            """ + DUE, DEAD, localTime(now), cursor, attempts, localTime(now)) == 1;
    }

    /** Compatibility for unclaimed failures only. Never persist a caller-provided diagnostic. */
    public int recordFailure(long eventCursor, String ignored, Instant now, int maxAttempts) {
        if (eventCursor < 1 || now == null || maxAttempts < 1) throw new IllegalArgumentException("invalid outbox failure");
        var attempts = jdbc.query("""
            SELECT attempt_count FROM tb_vision_pipeline_outbox_delivery
            WHERE event_cursor=? AND (status='PENDING' OR (status='RETRY_WAIT' AND next_retry_at<=?))
            """, (rs, i) -> rs.getInt(1), eventCursor, localTime(now));
        if (attempts.isEmpty()) return 0;
        int previous = attempts.get(0);
        Instant until = now.plusSeconds(30);
        return claim(eventCursor, previous, now, until)
            && finish(eventCursor, previous + 1, until, now, false, maxAttempts) ? 1 : 0;
    }

    /** Makes a dead letter eligible for delivery again while preserving its event cursor and payload. */
    public int retryDeadLetter(long eventCursor, Instant now) {
        return jdbc.update("""
            UPDATE tb_vision_pipeline_outbox_delivery SET status='PENDING', attempt_count=0,
              next_retry_at=NULL, last_error=NULL, update_time=?
            WHERE event_cursor=? AND status='DEAD_LETTER'
            """, localTime(now), eventCursor);
    }

    private static long backoffSeconds(int attempt) {
        return Math.min(300, 1L << Math.min(9, attempt - 1));
    }

    // MySQL TIMESTAMP has second precision. Round deadlines up so retries never run early.
    private static LocalDateTime deadline(Instant value) {
        return localTime(value.getNano() == 0 ? value : value.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1));
    }

    // JDBC 4.2 timestamps for server databases, ISO local text (as written by the producer) on SQLite.
    private static LocalDateTime localTime(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneId.systemDefault());
    }
}
