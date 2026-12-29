package io.github.lunasaw.voglander.client.domain.vision;

import java.time.Instant;

/** Input to a state store. expectedVersion is -1 for an unconditional read-after-lease CAS. */
public record VisionStateMutationCommand(String taskId, String nodeId, String stateKey, Boolean observed,
                                         long expectedVersion, long fencingToken, String transitionKey,
                                         String transitionDigest, String eventId, String imageAssetRef,
                                         Instant observedAt) {
    public VisionStateMutationCommand {
        if (taskId == null || taskId.isBlank() || nodeId == null || nodeId.isBlank()
            || stateKey == null || stateKey.isBlank()) throw new IllegalArgumentException("state identity is required");
        if (fencingToken <= 0) throw new IllegalArgumentException("fencing token must be positive");
        if (transitionKey != null && (transitionDigest == null || transitionDigest.isBlank())) {
            throw new IllegalArgumentException("transition digest is required when transition key is present");
        }
        if (observedAt == null) observedAt = Instant.now();
    }
}
