package io.github.lunasaw.voglander.service.vision.runtime;

import io.github.lunasaw.voglander.common.enums.vision.VisionTransitionTypeEnum;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/** Transaction-shaped state port. Implementations must make CAS, event and retention writes atomic. */
public interface VisionPipelineStateStore {
    Optional<State> read(String taskId, String nodeId, String stateKey);
    Mutation apply(StateChange change);

    record State(String taskId, String nodeId, String stateKey, boolean value, String valueSha256,
                 Instant lastObservedAt, Instant lastTransitionAt, String lastEventId, long version,
                 long fencingToken) { }
    record StateChange(String taskId, String nodeId, String stateKey, boolean value, String valueSha256,
                       Instant observedAt, long fencingToken, String transitionKey, String eventPayload,
                       String imageAssetRef) {
        public StateChange {
            if (taskId == null || taskId.isBlank() || nodeId == null || nodeId.isBlank()
                || stateKey == null || stateKey.isBlank() || valueSha256 == null || !valueSha256.matches("[a-f0-9]{64}")
                || observedAt == null || fencingToken < 1 || transitionKey == null || transitionKey.isBlank()) {
                throw new IllegalArgumentException("Invalid state change");
            }
        }
    }
    record Mutation(VisionTransitionTypeEnum transition, State state, String eventId, boolean eventWritten,
                    boolean duplicate) { }
}
