package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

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
    private final java.util.Set<String> inFlight = ConcurrentHashMap.newKeySet();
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
        return run(taskId, executionId, attempt, deviceId, channelId, releaseId, graphSha256, fencingToken, plan,
            null, VisionPipelineFrameRuntime.FrameControl.NONE);
    }

    FrameOutcome run(String taskId, String executionId, int attempt, String deviceId, String channelId,
        String releaseId, String graphSha256, long fencingToken, CompiledExecutionPlan plan,
        String previousFrame, VisionPipelineFrameRuntime.FrameControl control) {
        if (taskId == null || taskId.isBlank() || executionId == null || executionId.isBlank()
            || attempt < 1 || fencingToken < 1) throw new IllegalArgumentException("Invalid vision frame identity");
        if (!inFlight.add(taskId)) {
            return FrameOutcome.skipped(null, VisionStableErrorCode.VISION_FRAME_BUSY, health(taskId));
        }
        String frameId = previousFrame == null ? "frame_" + UUID.randomUUID().toString().replace("-", "") : previousFrame;
        try {
            Instant observedAt = control.observedAt(clock);
            var context = new VisionNodeExecutionContext(taskId, executionId, attempt, frameId, observedAt,
                new VisionNodeExecutionContext.Source(deviceId, channelId),
                new VisionNodeExecutionContext.Orchestration(releaseId, graphSha256), fencingToken,
                java.util.Set.of(), control.frameTtlSeconds());
            var result = control == VisionPipelineFrameRuntime.FrameControl.NONE
                ? runtime.execute(plan, context) : runtime.execute(plan, context, control);
            health.put(taskId, VisionRuntimeHealth.HEALTHY);
            return FrameOutcome.completed(frameId, result.output(), health(taskId));
        } catch (VisionRuntimeException failure) {
            health.put(taskId, VisionRuntimeHealth.DEGRADED);
            return FrameOutcome.failed(frameId, failure.code(), health(taskId));
        } catch (RuntimeException failure) {
            health.put(taskId, VisionRuntimeHealth.DEGRADED);
            return FrameOutcome.failed(frameId, VisionStableErrorCode.VISION_EVENT_OUTBOX_FAILED, health(taskId));
        } finally {
            inFlight.remove(taskId);
        }
    }

    public VisionRuntimeHealth health(String taskId) {
        return health.getOrDefault(taskId, VisionRuntimeHealth.HEALTHY);
    }

    void release(String taskId) {
        if (!inFlight.contains(taskId)) health.remove(taskId);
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
