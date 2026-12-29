package io.github.lunasaw.voglander.client.domain.vision;

import java.time.Instant;

/** Canonical event fact handed to an outbox transaction. */
public record VisionEventFact(String eventId, String transitionKey, String transitionDigest, String taskId,
                              String nodeId, String stateKey, String fromValue, String toValue,
                              String imageAssetRef, Instant occurredAt, long fencingToken) {
    public VisionEventFact {
        if (eventId == null || eventId.isBlank() || transitionKey == null || transitionKey.isBlank()
            || transitionDigest == null || transitionDigest.isBlank()) throw new IllegalArgumentException("event identity required");
    }
}
