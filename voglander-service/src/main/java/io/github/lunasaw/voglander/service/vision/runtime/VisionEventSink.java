package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Instant;

/** Platform event/outbox boundary. Implementations must use the same transaction as state CAS. */
@FunctionalInterface
public interface VisionEventSink {
    void append(EventRecord record);

    record EventRecord(String eventId, String taskId, String nodeId, String stateKey, boolean from, boolean to,
                       Instant observedAt, String imageAssetRef, String canonicalPayload) { }
    static VisionEventSink noop() { return ignored -> { }; }
}
