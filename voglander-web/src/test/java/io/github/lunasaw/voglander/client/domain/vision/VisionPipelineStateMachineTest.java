package io.github.lunasaw.voglander.client.domain.vision;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class VisionPipelineStateMachineTest {
    private final InMemoryVisionPipelineStatePort port = new InMemoryVisionPipelineStatePort();
    private final Instant now = Instant.parse("2026-12-29T07:00:00Z");

    @Test
    void repeatedFramesDoNotConsumeTheNextTransition() {
        port.acquireLease("task", 1);
        var first = port.mutate(VisionStateMutationCommand.person("task", "report", "f1", true,
            0, 1, "a1", now));
        assertEquals(VisionStateMutationResult.Status.BASELINED, first.status());
        for (int i = 2; i < 5; i++) {
            var same = port.mutate(VisionStateMutationCommand.person("task", "report", "f" + i, true,
                1, 1, "a" + i, now.plusSeconds(i)));
            assertEquals(VisionStateMutationResult.Status.UNCHANGED, same.status());
            assertEquals(1, same.state().version());
        }
        var change = VisionStateMutationCommand.person("task", "report", "f5", false,
            1, 1, "a5", now.plusSeconds(5));
        assertEquals(VisionStateMutationResult.Status.CHANGED, port.mutate(change).status());
        assertEquals(VisionStateMutationResult.Status.DUPLICATE, port.mutate(change).status());
        assertEquals("false", port.current("task", "report", "personPresence").valueJson());
    }

    @Test
    void personFactoryUsesStablePresenceIdentityAndAssetReference() {
        var first = VisionStateMutationCommand.person("task", "report", "frame-1", true,
            -1, 7, "img-1", now);
        var retry = VisionStateMutationCommand.person("task", "report", "frame-1", true,
            -1, 7, "img-1", now.plusSeconds(2));
        assertEquals("personPresence", first.stateKey());
        assertEquals(first.transitionKey(), retry.transitionKey());
        assertEquals(first.transitionDigest(), retry.transitionDigest());
        assertEquals(first.eventId(), retry.eventId());
        assertEquals("img-1", first.imageAssetRef());
    }

    @Test
    void baselinesAndOnlyChangesProduceEvents() {
        port.acquireLease("task", 1);
        var baseline = port.mutate(new VisionStateMutationCommand("task", "report", "personPresence", false,
            -1, 1, "transition-1", "digest-1", "event-1", "asset-a", now));
        assertEquals(VisionStateMutationResult.Status.BASELINED, baseline.status());
        assertNull(baseline.eventId());
        var unchanged = port.mutate(new VisionStateMutationCommand("task", "report", "personPresence", false,
            baseline.state().version(), 1, "transition-2", "digest-2", "event-2", "asset-b", now.plusSeconds(5)));
        assertEquals(VisionStateMutationResult.Status.UNCHANGED, unchanged.status());
        var changed = port.mutate(new VisionStateMutationCommand("task", "report", "personPresence", true,
            unchanged.state().version(), 1, "transition-3", "digest-3", "event-3", "asset-c", now.plusSeconds(10)));
        assertEquals(VisionStateMutationResult.Status.CHANGED, changed.status());
        assertEquals("event-3", changed.eventId());
    }

    @Test
    void duplicateIsIdempotentAndDigestConflictIsRejected() {
        port.acquireLease("task", 1);
        var command = new VisionStateMutationCommand("task", "report", "personPresence", true,
            -1, 1, "same-key", "same-digest", "event-1", "asset", now);
        port.mutate(command);
        var duplicate = port.mutate(command);
        assertEquals(VisionStateMutationResult.Status.DUPLICATE, duplicate.status());
        var conflict = port.mutate(new VisionStateMutationCommand("task", "report", "personPresence", true,
            -1, 1, "same-key", "other-digest", "event-2", "asset", now));
        assertEquals(VisionStableErrorCodeEnum.TRANSITION_DIGEST_CONFLICT, conflict.errorCode());
    }

    @Test
    void staleFenceAndUnknownCannotClearConfirmedState() {
        port.acquireLease("task", 2);
        var first = port.mutate(new VisionStateMutationCommand("task", "report", "personPresence", true,
            -1, 2, null, null, null, "asset", now));
        var stale = port.mutate(new VisionStateMutationCommand("task", "report", "personPresence", false,
            first.state().version(), 1, null, null, "old", "asset", now));
        assertEquals(VisionStableErrorCodeEnum.STALE_FENCING_TOKEN, stale.errorCode());
        var unknown = port.mutate(new VisionStateMutationCommand("task", "report", "personPresence", null,
            first.state().version(), 2, null, null, null, "asset", now.plusSeconds(1)));
        assertEquals(VisionStateMutationResult.Status.UNCHANGED, unknown.status());
        assertEquals("true", port.current("task", "report", "personPresence").valueJson());
    }
}
