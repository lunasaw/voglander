package io.github.lunasaw.voglander.service.vision.runtime;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.common.enums.vision.VisionTransitionTypeEnum;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Deterministic local provider used by the single-node POC and unit tests. */
public final class InMemoryVisionPipelineStateStore implements VisionPipelineStateStore {
    private final Map<String, State> states = new HashMap<>();
    private final Map<String, String> transitions = new HashMap<>();
    private final Map<String, Long> fences = new HashMap<>();
    private final Map<String, VisionEventSink.EventRecord> events = new HashMap<>();
    private final VisionEventSink sink;

    public InMemoryVisionPipelineStateStore() { this(VisionEventSink.noop()); }
    public InMemoryVisionPipelineStateStore(VisionEventSink sink) { this.sink = Objects.requireNonNull(sink); }

    @Override public synchronized Optional<State> read(String taskId, String nodeId, String stateKey) {
        return Optional.ofNullable(states.get(key(taskId, nodeId, stateKey)));
    }

    @Override public synchronized Mutation apply(StateChange change) {
        String stateKey = key(change.taskId(), change.nodeId(), change.stateKey());
        long currentFence = fences.getOrDefault(change.taskId(), 0L);
        if (change.fencingToken() < currentFence) throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
        fences.put(change.taskId(), change.fencingToken());
        String digest = digest(change.eventPayload() == null ? "" : change.eventPayload());
        String previousDigest = transitions.get(change.transitionKey());
        if (previousDigest != null) {
            if (!previousDigest.equals(digest)) throw new VisionRuntimeException(VisionStableErrorCode.VISION_STATE_CONFLICT,
                "Transition idempotency summary conflict");
            State existing = states.get(stateKey);
            return new Mutation(VisionTransitionTypeEnum.UNCHANGED, existing, existing == null ? null : existing.lastEventId(), false, true);
        }
        State previous = states.get(stateKey);
        if (previous != null && change.fencingToken() < previous.fencingToken()) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
        }
        VisionTransitionTypeEnum transition;
        boolean event = false;
        String eventId = previous == null ? null : previous.lastEventId();
        Instant lastTransition = previous == null ? null : previous.lastTransitionAt();
        if (previous == null) transition = VisionTransitionTypeEnum.BASELINE;
        else if (previous.value() == change.value()) transition = VisionTransitionTypeEnum.UNCHANGED;
        else {
            transition = change.value() ? VisionTransitionTypeEnum.PERSON_PRESENT : VisionTransitionTypeEnum.PERSON_ABSENT;
            event = true;
            eventId = "ve_" + UUID.nameUUIDFromBytes((change.taskId() + "|" + change.nodeId() + "|" + change.transitionKey())
                .getBytes(StandardCharsets.UTF_8));
            lastTransition = change.observedAt();
        }
        State updated = new State(change.taskId(), change.nodeId(), change.stateKey(), change.value(), change.valueSha256(),
            change.observedAt(), lastTransition, eventId, previous == null ? 1 : previous.version() + 1, change.fencingToken());
        // The local sink is invoked before publishing the new map entry, preserving atomic semantics on failure.
        if (event) {
            VisionEventSink.EventRecord record = new VisionEventSink.EventRecord(eventId, change.taskId(), change.nodeId(),
                change.stateKey(), previous.value(), change.value(), change.observedAt(), change.imageAssetRef(), change.eventPayload());
            sink.append(record);
            events.put(eventId, record);
        }
        states.put(stateKey, updated);
        transitions.put(change.transitionKey(), digest);
        return new Mutation(transition, updated, eventId, event, false);
    }

    public synchronized Map<String, VisionEventSink.EventRecord> events() { return Map.copyOf(events); }

    private static String key(String task, String node, String state) { return task + '\u0000' + node + '\u0000' + state; }
    private static String digest(String value) {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
