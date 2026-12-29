package io.github.lunasaw.voglander.client.domain.vision;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Thread-safe state/CAS core used by repository-backed state stores and unit tests.
 * The map is deliberately small and represents current facts only, never frame history.
 */
public final class VisionPipelineStateMachine {
    private final Map<StateKey, VisionPipelineState> states = new HashMap<>();
    private final Map<String, String> transitionDigests = new HashMap<>();
    private final Map<String, Long> fencingTokens = new HashMap<>();

    public synchronized void acquireLease(String taskId, long fencingToken) {
        if (taskId == null || taskId.isBlank() || fencingToken <= 0) throw new IllegalArgumentException("invalid lease");
        fencingTokens.merge(taskId, fencingToken, Math::max);
    }

    public synchronized VisionPipelineState current(String taskId, String nodeId, String stateKey) {
        return states.getOrDefault(new StateKey(taskId, nodeId, stateKey),
            VisionPipelineState.unknown(taskId, nodeId, stateKey));
    }

    /** Synchronize a database read before applying a local CAS operation. */
    public synchronized void sync(VisionPipelineState state) {
        states.put(new StateKey(state.taskId(), state.nodeId(), state.stateKey()), state);
    }

    /** Apply a valid boolean/UNKNOWN observation with version and fencing CAS. */
    public synchronized VisionStateMutationResult apply(String taskId, String nodeId, String stateKey,
        Boolean observed, long expectedVersion, long fencingToken, String transitionKey, String transitionDigest,
        String eventId, Instant observedAt) {
        Objects.requireNonNull(observedAt, "observedAt");
        Long currentToken = fencingTokens.get(taskId);
        if (currentToken == null || fencingToken != currentToken) {
            return reject(taskId, nodeId, stateKey, VisionStableErrorCodeEnum.STALE_FENCING_TOKEN);
        }
        StateKey key = new StateKey(taskId, nodeId, stateKey);
        VisionPipelineState before = states.getOrDefault(key, VisionPipelineState.unknown(taskId, nodeId, stateKey));
        // UNKNOWN is a diagnostic observation only. It must never clear the last confirmed state.
        if (observed == null) {
            return new VisionStateMutationResult(VisionStateMutationResult.Status.UNCHANGED, before, null,
                VisionStableErrorCodeEnum.NONE);
        }
        if (transitionKey != null && !transitionKey.isBlank()) {
            String previousDigest = transitionDigests.get(transitionKey);
            if (previousDigest != null) {
                if (!previousDigest.equals(transitionDigest)) {
                    return new VisionStateMutationResult(VisionStateMutationResult.Status.REJECTED, before, null,
                        VisionStableErrorCodeEnum.TRANSITION_DIGEST_CONFLICT);
                }
                return new VisionStateMutationResult(VisionStateMutationResult.Status.DUPLICATE, before, eventId,
                    VisionStableErrorCodeEnum.TRANSITION_DUPLICATE);
            }
        }
        if (expectedVersion >= 0 && expectedVersion != before.version()) {
            return new VisionStateMutationResult(VisionStateMutationResult.Status.REJECTED, before, null,
                VisionStableErrorCodeEnum.STATE_VERSION_CONFLICT);
        }
        String value = observed == null ? "null" : observed.toString();
        String digest = VisionPipelineState.sha256(value);
        if (digest.equals(before.valueSha256())) {
            if (transitionKey != null && !transitionKey.isBlank()) transitionDigests.put(transitionKey, transitionDigest);
            VisionPipelineState same = new VisionPipelineState(taskId, nodeId, stateKey, value, digest,
                before.version(), observedAt, before.lastTransitionAt(), before.lastEventId(), fencingToken);
            states.put(key, same);
            return new VisionStateMutationResult(VisionStateMutationResult.Status.UNCHANGED, same, null,
                VisionStableErrorCodeEnum.NONE);
        }
        boolean baseline = before.version() == 0 && "null".equals(before.valueJson());
        long version = before.version() + 1;
        VisionPipelineState next = new VisionPipelineState(taskId, nodeId, stateKey, value, digest, version,
            observedAt, baseline ? null : observedAt, baseline ? null : eventId, fencingToken);
        states.put(key, next);
        if (transitionKey != null && !transitionKey.isBlank()) transitionDigests.put(transitionKey, transitionDigest);
        return new VisionStateMutationResult(baseline ? VisionStateMutationResult.Status.BASELINED
            : VisionStateMutationResult.Status.CHANGED, next, baseline ? null : eventId, VisionStableErrorCodeEnum.NONE);
    }

    private VisionStateMutationResult reject(String taskId, String nodeId, String stateKey,
        VisionStableErrorCodeEnum code) {
        return new VisionStateMutationResult(VisionStateMutationResult.Status.REJECTED,
            current(taskId, nodeId, stateKey), null, code);
    }

    private record StateKey(String taskId, String nodeId, String stateKey) { }
}
