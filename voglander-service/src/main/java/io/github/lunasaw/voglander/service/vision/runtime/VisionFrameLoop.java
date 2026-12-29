package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;

/** Runs at most one frame per task and keeps a frame failure local to that task. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionFrameLoop {
    private final VisionPipelineFrameRuntime runtime;
    private final Clock clock;
    private final Map<String, AtomicBoolean> inFlight = new ConcurrentHashMap<>();
    private final Map<String, VisionRuntimeHealth> health = new ConcurrentHashMap<>();

    @Autowired
    public VisionFrameLoop(VisionPipelineFrameRuntime runtime) {
        this(runtime, Clock.systemUTC());
    }

    public VisionFrameLoop(VisionPipelineFrameRuntime runtime, Clock clock) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public FrameOutcome run(String taskId, String executionId, int attempt, String deviceId, String channelId,
        String releaseId, String graphSha256, long fencingToken, CompiledExecutionPlan plan) {
        if (taskId == null || taskId.isBlank() || executionId == null || executionId.isBlank()
            || attempt < 1 || fencingToken < 1) throw new IllegalArgumentException("Invalid vision frame identity");
        AtomicBoolean busy = inFlight.computeIfAbsent(taskId, ignored -> new AtomicBoolean());
        if (!busy.compareAndSet(false, true)) {
            return FrameOutcome.skipped(null, VisionStableErrorCode.VISION_FRAME_BUSY, health(taskId));
        }
        String frameId = "frame_" + UUID.randomUUID().toString().replace("-", "");
        Instant observedAt = clock.instant();
        var context = new VisionNodeExecutionContext(taskId, executionId, attempt, frameId, observedAt,
            new VisionNodeExecutionContext.Source(deviceId, channelId),
            new VisionNodeExecutionContext.Orchestration(releaseId, graphSha256), fencingToken, java.util.Set.of());
        try {
            VisionPipelineFrameRuntime.FrameResult result = runtime.execute(plan, context);
            health.put(taskId, VisionRuntimeHealth.HEALTHY);
            return FrameOutcome.completed(frameId, result.output(), health(taskId));
        } catch (VisionRuntimeException failure) {
            health.put(taskId, VisionRuntimeHealth.DEGRADED);
            return FrameOutcome.failed(frameId, failure.code(), health(taskId));
        } catch (RuntimeException failure) {
            health.put(taskId, VisionRuntimeHealth.DEGRADED);
            return FrameOutcome.failed(frameId, VisionStableErrorCode.VISION_EVENT_OUTBOX_FAILED, health(taskId));
        } finally {
            busy.set(false);
        }
    }

    public VisionRuntimeHealth health(String taskId) {
        return health.getOrDefault(taskId, VisionRuntimeHealth.HEALTHY);
    }

    public enum VisionRuntimeHealth { HEALTHY, DEGRADED }

    public record FrameOutcome(String frameId, Status status, Map<String, Object> output,
                               VisionStableErrorCode errorCode, VisionRuntimeHealth health) {
        public FrameOutcome {
            output = output == null ? Map.of() : Map.copyOf(output);
        }
        static FrameOutcome completed(String frameId, Map<String, Object> output, VisionRuntimeHealth health) {
            return new FrameOutcome(frameId, Status.COMPLETED, output, null, health);
        }
        static FrameOutcome skipped(String frameId, VisionStableErrorCode code, VisionRuntimeHealth health) {
            return new FrameOutcome(frameId, Status.SKIPPED, Map.of(), code, health);
        }
        static FrameOutcome failed(String frameId, VisionStableErrorCode code, VisionRuntimeHealth health) {
            return new FrameOutcome(frameId, Status.FAILED, Map.of(), code, health);
        }
        public enum Status { COMPLETED, SKIPPED, FAILED }
    }
}
