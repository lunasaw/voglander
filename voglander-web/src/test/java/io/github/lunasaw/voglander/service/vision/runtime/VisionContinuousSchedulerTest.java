package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VisionContinuousSchedulerTest {
    @Test
    void keepsTheLeaseAliveDuringLongIntervalsAndOnlyResumesAfterPause() {
        var time = new java.util.concurrent.atomic.AtomicLong();
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { throw new UnsupportedOperationException(); }
            @Override public Instant instant() { return Instant.ofEpochMilli(time.get()); }
        };
        var starts = new ArrayList<Long>();
        var heartbeats = new ArrayList<Long>();
        var scheduler = new VisionContinuousScheduler(clock, delay -> time.addAndGet(delay.toMillis()));
        scheduler.run(20, 3, () -> heartbeats.add(time.get()), ACTIVE,
            () -> time.get() >= 20_000 && time.get() < 24_000, Duration.ofSeconds(2), frame -> {
                starts.add(time.get());
                return VisionFrameLoop.FrameOutcome.completed("frame_" + frame, java.util.Map.of(),
                    VisionFrameLoop.VisionRuntimeHealth.HEALTHY);
            }, ignored -> { });
        assertEquals(List.of(0L, 24_000L, 44_000L), starts);
        for (int i = 1; i < heartbeats.size(); i++) {
            org.junit.jupiter.api.Assertions.assertTrue(heartbeats.get(i) - heartbeats.get(i - 1) <= 2000);
        }
    }

    @Test
    void lostLeaseInterruptsTheWaitBeforeTheNextFrame() {
        var beats = new java.util.concurrent.atomic.AtomicInteger();
        var starts = new ArrayList<Integer>();
        var waits = new ArrayList<Duration>();
        var scheduler = new VisionContinuousScheduler(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), waits::add);
        var failure = assertThrows(VisionRuntimeException.class, () ->
            scheduler.run(600, 0, () -> beats.incrementAndGet() < 3, ACTIVE, () -> false,
                Duration.ofSeconds(3), frame -> {
                    starts.add(frame);
                    return VisionFrameLoop.FrameOutcome.completed("frame_" + frame, java.util.Map.of(),
                        VisionFrameLoop.VisionRuntimeHealth.HEALTHY);
                }, ignored -> { }));
        assertEquals(List.of(0), starts);
        assertEquals(List.of(Duration.ofSeconds(3), Duration.ofSeconds(3)), waits);
        assertEquals(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE, failure.code());
    }

    @Test
    void skipsMissedSlotsAfterSlowInferenceWithoutBursting() {
        var time = new java.util.concurrent.atomic.AtomicReference<>(Instant.EPOCH);
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { throw new UnsupportedOperationException(); }
            @Override public Instant instant() { return time.get(); }
        };
        var starts = new ArrayList<Long>();
        var scheduler = new VisionContinuousScheduler(clock, delay -> time.updateAndGet(t -> t.plus(delay)));
        scheduler.run(5, 3, () -> true, ACTIVE, frame -> {
            starts.add(clock.instant().getEpochSecond());
            if (frame == 0) time.set(Instant.ofEpochSecond(12));
            return VisionFrameLoop.FrameOutcome.completed("frame_" + frame, java.util.Map.of(),
                VisionFrameLoop.VisionRuntimeHealth.HEALTHY);
        }, ignored -> { });
        assertEquals(List.of(0L, 15L, 20L), starts);
    }

    private static final TaskCancellationToken ACTIVE = new TaskCancellationToken() {
        @Override public boolean isCancellationRequested() { return false; }
        @Override public void throwIfCancellationRequested() { }
    };

    @Test
    void schedulesFixedCadenceAndReportsEveryFrame() {
        List<Duration> sleeps = new ArrayList<>();
        List<Integer> progress = new ArrayList<>();
        var scheduler = new VisionContinuousScheduler(
            Clock.fixed(Instant.parse("2026-12-29T08:00:00Z"), ZoneOffset.UTC), sleeps::add);
        var result = scheduler.run(5, 3, () -> true, ACTIVE,
            frame -> VisionFrameLoop.FrameOutcome.completed("frame_" + frame, java.util.Map.of(),
                VisionFrameLoop.VisionRuntimeHealth.HEALTHY), progress::add);
        assertEquals(3, result.frames());
        assertEquals(List.of(5L, 5L, 5L), sleeps.stream().map(Duration::getSeconds).toList());
        assertEquals(List.of(1, 2, 3), progress);
    }

    @Test
    void stopsBeforeStartingAFrameWhenLeaseIsLost() {
        var scheduler = new VisionContinuousScheduler(Clock.systemUTC(), ignored -> { });
        var failure = assertThrows(VisionRuntimeException.class, () -> scheduler.run(5, 0, () -> false, ACTIVE,
            frame -> { throw new AssertionError("frame must not start"); }, ignored -> { }));
        assertEquals(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE, failure.code());
    }

    @Test
    void observesCancellationBetweenFrameSlots() {
        AtomicBoolean cancelled = new AtomicBoolean();
        TaskCancellationToken token = new TaskCancellationToken() {
            @Override public boolean isCancellationRequested() { return cancelled.get(); }
            @Override public void throwIfCancellationRequested() {
                if (cancelled.get()) throw new IllegalStateException("cancelled");
            }
        };
        var scheduler = new VisionContinuousScheduler(Clock.systemUTC(), ignored -> cancelled.set(true));
        assertThrows(IllegalStateException.class, () -> scheduler.run(5, 0, () -> true, token,
            frame -> VisionFrameLoop.FrameOutcome.completed("frame_" + frame, java.util.Map.of(),
                VisionFrameLoop.VisionRuntimeHealth.HEALTHY), ignored -> { }));
    }
}
