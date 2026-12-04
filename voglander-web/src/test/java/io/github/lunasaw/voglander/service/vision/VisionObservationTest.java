package io.github.lunasaw.voglander.service.vision;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

class VisionObservationTest {
    private static final Instant TIME = Instant.parse("2026-12-03T09:00:00Z");
    private static final VisionObservation.FrameBox BOX = new VisionObservation.FrameBox(10, 20, 30, 40);

    @Test void missesAndFailuresNeverBecomeMapEvents() {
        var channel = new VisionObservation.Channel("device-a", "a", null);
        var miss = new VisionObservation.Sample(VisionObservation.Verdict.MISS, TIME, null, null, null, 0, null);
        var failed = new VisionObservation.Sample(VisionObservation.Verdict.ERROR, TIME, null, null, null, 0, null);
        assertTrue(VisionObservation.from("task-a", "execution-a", channel, List.of(miss, failed)).isEmpty());
    }

    @Test void unpositionedHitsRetainReplayAndHistoricalTimestamp() {
        var channel = new VisionObservation.Channel("device-a", "a", null);
        var hit = hit(7_250);
        var event = VisionObservation.from("task-a", "execution-a", channel, List.of(hit)).get(0);
        assertEquals(TIME, event.occurredAt());
        assertNull(event.position());
        assertEquals("abcdef1234567890abcdef1234567890.mp4", event.clip());
        assertEquals(7_250, event.clipOffsetMs());
        assertEquals(BOX, event.box());
    }

    @Test void retriesDeduplicateButTaskAndChannelScopesRemainDistinct() {
        var channel = new VisionObservation.Channel("device-a", "a", new VisionObservation.Position(116.4, 39.9));
        var duplicate = VisionObservation.from("task-a", "execution-a", channel, List.of(hit(0), hit(0)));
        assertEquals(1, duplicate.size());
        var event = duplicate.get(0);
        assertEquals(event.eventId(), VisionObservation.from("task-a", "execution-a", channel, List.of(hit(0))).get(0).eventId());
        assertNotEquals(event.eventId(), VisionObservation.from("task-b", "execution-a", channel, List.of(hit(0))).get(0).eventId());
        assertNotEquals(event.eventId(), VisionObservation.from("task-a", "execution-a",
            new VisionObservation.Channel("device-b", "a", null), List.of(hit(0))).get(0).eventId());
        assertEquals(116.4, event.position().longitude());
    }

    @Test void rejectsExternalEvidenceAndInvalidGeometry() {
        assertThrows(IllegalArgumentException.class,
            () -> new VisionObservation.Sample(VisionObservation.Verdict.HIT, TIME, BOX, "https://example.com/a.jpg", null, 0, 0.9));
        assertThrows(IllegalArgumentException.class, () -> new VisionObservation.Position(Double.NaN, 39.9));
        assertThrows(IllegalArgumentException.class, () -> new VisionObservation.FrameBox(0, 0, 0, 1));
        assertThrows(IllegalArgumentException.class,
            () -> new VisionObservation.Sample(VisionObservation.Verdict.HIT, TIME, BOX, null, null, 0, 0.9));
    }

    private VisionObservation.Sample hit(long offset) {
        return new VisionObservation.Sample(VisionObservation.Verdict.HIT, TIME, BOX,
            "0123456789abcdef0123456789abcdef.jpg", "abcdef1234567890abcdef1234567890.mp4", offset, 0.94);
    }
}
