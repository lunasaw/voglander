package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;

/** Runs frame slots at a fixed cadence while retaining the current task lease. */
public final class VisionContinuousScheduler {
    private final Clock clock;
    private final Sleeper sleeper;

    public VisionContinuousScheduler() {
        this(Clock.systemUTC(), duration -> {
            try {
                long millis = duration.toMillis();
                int nanos = duration.minusMillis(millis).getNano();
                Thread.sleep(millis, nanos);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        });
    }

    VisionContinuousScheduler(Clock clock, Sleeper sleeper) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
    }

    /**
     * Runs until cancellation, lease loss, or maxFrames. A maxFrames value of zero is continuous.
     */
    public ScheduleResult run(int intervalSeconds, int maxFrames, BooleanSupplier heartbeat,
        TaskCancellationToken cancellation, IntFunction<VisionFrameLoop.FrameOutcome> frameRunner,
        IntConsumer progress) {
        return run(intervalSeconds, maxFrames, heartbeat, cancellation, () -> false, Duration.ofSeconds(5),
            frameRunner, progress);
    }

    public ScheduleResult run(int intervalSeconds, int maxFrames, BooleanSupplier heartbeat,
        TaskCancellationToken cancellation, BooleanSupplier paused, Duration refreshInterval,
        IntFunction<VisionFrameLoop.FrameOutcome> frameRunner, IntConsumer progress) {
        if (intervalSeconds < 1 || maxFrames < 0 || heartbeat == null || cancellation == null
            || frameRunner == null || progress == null || paused == null || refreshInterval == null
            || refreshInterval.isZero() || refreshInterval.isNegative()) {
            throw new IllegalArgumentException("invalid continuous schedule");
        }
        Instant nextSlot = clock.instant();
        int frames = 0;
        VisionFrameLoop.FrameOutcome last = null;
        while (maxFrames == 0 || frames < maxFrames) {
            renew(heartbeat, cancellation);
            while (paused.getAsBoolean()) {
                waitFor(refreshInterval);
                renew(heartbeat, cancellation);
                // Re-anchor the cadence on resume. Paused slots never become queued work.
                nextSlot = clock.instant();
            }
            last = Objects.requireNonNull(frameRunner.apply(frames), "frame outcome");
            frames++;
            progress.accept(frames);
            if (maxFrames > 0 && frames >= maxFrames) break;
            nextSlot = nextSlot.plusSeconds(intervalSeconds);
            Instant now = clock.instant();
            if (nextSlot.isBefore(now)) {
                // Skip expired slots in constant time even after a long worker stall.
                long elapsed = Duration.between(nextSlot, now).dividedBy(Duration.ofSeconds(intervalSeconds));
                nextSlot = nextSlot.plusSeconds(elapsed * intervalSeconds);
                if (nextSlot.isBefore(now)) nextSlot = nextSlot.plusSeconds(intervalSeconds);
            }
            Duration delay = Duration.between(now, nextSlot);
            while (delay.compareTo(refreshInterval) > 0) {
                waitFor(refreshInterval);
                renew(heartbeat, cancellation);
                Duration remaining = Duration.between(clock.instant(), nextSlot);
                delay = delay.minus(refreshInterval);
                if (remaining.compareTo(delay) < 0) delay = remaining;
            }
            if (!delay.isNegative() && !delay.isZero()) waitFor(delay);
        }
        return new ScheduleResult(frames, last);
    }

    private static void renew(BooleanSupplier heartbeat, TaskCancellationToken cancellation) {
        cancellation.throwIfCancellationRequested();
        if (!heartbeat.getAsBoolean()) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
        }
    }

    private void waitFor(Duration delay) {
        try {
            sleeper.sleep(delay);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
        }
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    public record ScheduleResult(int frames, VisionFrameLoop.FrameOutcome lastOutcome) {
        public ScheduleResult {
            if (frames < 1 || lastOutcome == null) throw new IllegalArgumentException("schedule has no frame");
        }
    }
}
