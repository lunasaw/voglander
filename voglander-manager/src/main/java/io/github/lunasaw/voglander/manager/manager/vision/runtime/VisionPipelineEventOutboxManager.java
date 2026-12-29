package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.Instant;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.repository.vision.runtime.VisionPipelineEventOutboxRepository;
import lombok.RequiredArgsConstructor;

/** Delivery ownership is independent of the current frame, task lease and evidence retention. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionPipelineEventOutboxManager {
    private static final int MAX_ATTEMPTS = 3;
    private static final int LEASE_SECONDS = 30;
    private final VisionPipelineEventOutboxRepository repository;

    public record Candidate(long cursor, int attempts) {
        public boolean exhausted() { return attempts >= MAX_ATTEMPTS; }
    }

    public record Claim(long cursor, int attempt, Instant until) {
        public boolean finalAttempt() { return attempt >= MAX_ATTEMPTS; }
    }

    /** The committed cursor orders transitions. Preserve the canonical string verbatim, including extra fields. */
    public record Event(long eventCursor, String siteKey, String taskId, String nodeId, String eventId,
                        String transitionKey, String imageAssetRef, String canonicalPayload) {
        @Override public String toString() { return "VisionOutboxEvent[cursor=" + eventCursor + "]"; }
    }

    public List<Candidate> due(Instant now, int limit) {
        return repository.due(now, limit).stream().map(row -> new Candidate(row.eventCursor(), row.attemptCount())).toList();
    }

    public boolean exhaust(Candidate row, Instant now) {
        return row.exhausted() && repository.exhaust(row.cursor(), row.attempts(), now);
    }

    public Claim claim(Candidate row, Instant now) {
        Instant until = now.plusSeconds(LEASE_SECONDS);
        if (row.exhausted() || !repository.claim(row.cursor(), row.attempts(), now, until)) return null;
        return new Claim(row.cursor(), row.attempts() + 1, until);
    }

    public Event event(Claim claim) {
        var event = repository.event(claim.cursor());
        if (event == null || !VisionPipelineState.sha256(event.payload()).equals(event.digest())) return null;
        var payload = JSON.parseObject(event.payload());
        if (payload == null || !event.taskId().equals(payload.get("taskId"))
            || !(payload.get("transitionKey") instanceof String key) || key.isBlank()
            || !(payload.get("imageAssetRef") instanceof String asset) || asset.isBlank()) {
            return null;
        }
        return new Event(claim.cursor(), event.siteKey(), event.taskId(), event.nodeId(), event.eventId(),
            key, asset, event.payload());
    }

    public boolean finish(Claim claim, Instant now, boolean delivered) {
        return repository.finish(claim.cursor(), claim.attempt(), claim.until(), now, delivered, MAX_ATTEMPTS);
    }

    public boolean retryDeadLetter(long cursor, Instant now) {
        return repository.retryDeadLetter(cursor, now) == 1;
    }
}
