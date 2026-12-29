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
        if (intervalSeconds < 1 || maxFrames < 0 || heartbeat == null || cancellation == null
            || frameRunner == null || progress == null) {
            throw new IllegalArgumentException("invalid continuous schedule");
        }
        Instant nextSlot = clock.instant();
        int frames = 0;
        VisionFrameLoop.FrameOutcome last = null;
        while (maxFrames == 0 || frames < maxFrames) {
            cancellation.throwIfCancellationRequested();
            if (!heartbeat.getAsBoolean()) {
                throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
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
            if (!delay.isNegative() && !delay.isZero()) {
                try {
                    sleeper.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
                }
            }
        }
        return new ScheduleResult(frames, last);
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
