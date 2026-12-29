package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.Set;
import java.util.Objects;

import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.client.domain.task.RetryDecision;
import io.github.lunasaw.voglander.client.domain.task.TaskAttemptContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.domain.task.TaskResultReference;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineRuntimeContext;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationCommand;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineStateManager;

/** Durable task adapter for one bounded frame attempt of a continuous pipeline. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionPipelineTaskHandler implements LongTaskHandler {
    public static final String TYPE = "VISION_PIPELINE";
    private static final int PAYLOAD_VERSION = 1;
    private static final Set<String> ROOT_FIELDS = Set.of("payloadVersion", "runtimeMode", "orchestration",
        "source", "sampling", "planJson", "fencingToken");
    private final VisionFrameLoop frameLoop;
    private final VisionContinuousScheduler scheduler;
    private final Optional<VisionOrchestrationReleaseResolver> releases;
    private final Optional<VisionPipelineStateManager> stateManager;
    private final OrchestrationCompiler compiler = new OrchestrationCompiler();

    @Autowired
    public VisionPipelineTaskHandler(VisionFrameLoop frameLoop,
        Optional<VisionOrchestrationReleaseResolver> releases,
        Optional<VisionPipelineStateManager> stateManager) {
        this(frameLoop, releases, stateManager, new VisionContinuousScheduler());
    }

    VisionPipelineTaskHandler(VisionFrameLoop frameLoop,
        Optional<VisionOrchestrationReleaseResolver> releases,
        Optional<VisionPipelineStateManager> stateManager, VisionContinuousScheduler scheduler) {
        this.frameLoop = Objects.requireNonNull(frameLoop);
        this.releases = Objects.requireNonNull(releases);
        this.stateManager = Objects.requireNonNull(stateManager);
        this.scheduler = Objects.requireNonNull(scheduler);
    }

    @Override public String taskType() { return TYPE; }
    @Override public int payloadVersion() { return PAYLOAD_VERSION; }
    @Override public TaskCapabilities capabilities() { return new TaskCapabilities(true, true, false, true, false); }

    @Override public void validate(TaskCreateContext context, JSONObject payload) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            throw new IllegalArgumentException("vision pipeline owner is required");
        }
        parse(payload);
    }

    @Override public TaskExecutionResult execute(LongTaskContext context, JSONObject payload) {
        if (context == null) throw new IllegalArgumentException("task context is required");
        JSONObject root = parse(payload);
        if (!context.heartbeat()) throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
        JSONObject orchestration = root.getJSONObject("orchestration");
        JSONObject source = root.getJSONObject("source");
        long fence = root.getLongValue("fencingToken", Math.max(1, context.attempt()));
        String releaseId = orchestration.getString("releaseId");
        String graphSha = orchestration.getString("graphSha256");
        String planSha = orchestration.getString("planSha256");
        CompiledExecutionPlan plan = resolvePlan(root, releaseId, graphSha, planSha);
        int intervalSeconds = samplingInterval(root);
        int maxFrames = maxFrames(root);
        VisionContinuousScheduler.ScheduleResult schedule = scheduler.run(intervalSeconds, maxFrames,
            context::heartbeat, context.cancellationToken(), context::isPaused, context.leaseRefreshInterval(), frame -> {
                VisionFrameLoop.FrameOutcome outcome = frameLoop.run(context.taskId(), context.executionId(),
                    context.attempt(), source.getString("deviceId"), source.getString("channelId"), releaseId,
                    graphSha, fence, plan);
                // Each frame is a durable observation. Persist it before scheduling the next slot so
                // a long-running task does not lose intermediate state transitions.
                try {
                    persistPresence(context, fence, outcome);
                } catch (VisionRuntimeException failure) {
                    if (failure.code() == VisionStableErrorCode.VISION_FENCING_TOKEN_STALE) throw failure;
                    return VisionFrameLoop.FrameOutcome.failed(outcome.frameId(), failure.code(),
                        VisionFrameLoop.VisionRuntimeHealth.DEGRADED);
                } catch (RuntimeException failure) {
                    return VisionFrameLoop.FrameOutcome.failed(outcome.frameId(), VisionStableErrorCode.VISION_EVENT_OUTBOX_FAILED,
                        VisionFrameLoop.VisionRuntimeHealth.DEGRADED);
                }
                return outcome;
            }, frame -> {
                long current = Math.addExact(context.initialProgress(), frame);
                context.reportProgress(current, 0, "vision frame " + current);
            });
        VisionFrameLoop.FrameOutcome outcome = schedule.lastOutcome();
        JSONObject summary = JSONObject.of("frameId", outcome.frameId(), "frames", schedule.frames(),
            "status", outcome.status().name(),
            "health", outcome.health().name(), "errorCode", outcome.errorCode() == null ? null : outcome.errorCode().name(),
            "output", outcome.output());
        return new TaskExecutionResult(new TaskResultReference("VISION_PIPELINE_FRAME", outcome.frameId() == null
            ? context.executionId() : outcome.frameId()), summary, summary, null);
    }

    private void persistPresence(LongTaskContext context, long fence, VisionFrameLoop.FrameOutcome outcome) {
        if (outcome.status() != VisionFrameLoop.FrameOutcome.Status.COMPLETED || stateManager.isEmpty()) return;
        Object value = outcome.output().get("hasPerson");
        Object asset = outcome.output().get("imageAssetRef");
        if (!(value instanceof Boolean hasPerson) || !(asset instanceof String imageAssetRef)) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID);
        }
        VisionPipelineStateManager manager = stateManager.get();
        VisionPipelineState current = manager.current(context.taskId(), "report", "personPresence");
        VisionStateMutationCommand command = VisionStateMutationCommand.person(context.taskId(), "report",
            outcome.frameId(), hasPerson, current.version(), fence, imageAssetRef, java.time.Instant.now());
        java.time.Instant now = java.time.Instant.now();
        var mutation = manager.apply(command, new VisionPipelineRuntimeContext("default", context.executionId(), context.attempt(),
            outcome.frameId(), context.claimToken(), context.scheduleVersion(), now));
        if (!mutation.accepted()) {
            throw new VisionRuntimeException(switch (mutation.errorCode()) {
                case LEASE_EXPIRED, STALE_FENCING_TOKEN -> VisionStableErrorCode.VISION_FENCING_TOKEN_STALE;
                case ASSET_NOT_READY -> VisionStableErrorCode.VISION_ASSET_NOT_READY;
                default -> VisionStableErrorCode.VISION_STATE_CONFLICT;
            });
        }
    }

    @Override public RetryDecision classify(Throwable throwable, TaskAttemptContext context) {
        if (throwable instanceof VisionRuntimeException vision) {
            boolean retry = switch (vision.code()) {
                case VISION_SOURCE_UNAVAILABLE, VISION_IMAGE_ASSET_FAILED, VISION_PYTHON_WORKER_UNAVAILABLE,
                    VISION_PYTHON_WORKER_TIMEOUT, VISION_ASSET_READ_FAILED, VISION_EVENT_OUTBOX_FAILED -> true;
                default -> false;
            };
            return retry ? RetryDecision.retryable(vision.code().name(), "视觉帧暂不可用")
                : RetryDecision.permanent(vision.code().name(), "视觉帧被拒绝");
        }
        return RetryDecision.permanent("VISION_PIPELINE_FAILED", "视觉帧未完成");
    }

    private CompiledExecutionPlan resolvePlan(JSONObject root, String releaseId, String graphSha, String planSha) {
        VisionOrchestrationReleaseResolver resolver = releases.orElse(null);
        if (resolver != null) return requirePlan(resolver.resolve(releaseId, graphSha, planSha), graphSha, planSha);
        String planJson = root.getString("planJson");
        if (planJson == null || planJson.isBlank()) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_RELEASE_NOT_FOUND);
        }
        return requirePlan(compiler.compile(planJson), graphSha, planSha);
    }

    private static CompiledExecutionPlan requirePlan(CompiledExecutionPlan plan, String graphSha, String planSha) {
        if (plan == null) throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_RELEASE_NOT_FOUND);
        if (!plan.graphSha256().equals(graphSha) || !plan.planSha256().equals(planSha)) {
            throw new VisionRuntimeException(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH);
        }
        return plan;
    }

    private static JSONObject parse(JSONObject payload) {
        if (payload == null || !ROOT_FIELDS.containsAll(payload.keySet())
            || payload.getIntValue("payloadVersion") != PAYLOAD_VERSION
            || !"CONTINUOUS".equals(payload.getString("runtimeMode"))) {
            throw new IllegalArgumentException("Invalid vision pipeline payload");
        }
        JSONObject orchestration = payload.getJSONObject("orchestration");
        JSONObject source = payload.getJSONObject("source");
        JSONObject sampling = payload.getJSONObject("sampling");
        if (orchestration == null || source == null || sampling == null
            || !safe(orchestration.getString("releaseId")) || !sha(orchestration.getString("graphSha256"))
            || !sha(orchestration.getString("planSha256")) || !safe(source.getString("deviceId"))
            || !safe(source.getString("channelId")) || !safe(source.getString("sourceMode"))
            || sampling.getIntValue("intervalSeconds", 5) < 5 || sampling.getIntValue("frameTtlSeconds", 900) < 1
            || sampling.getIntValue("maxFrames", 0) < 0) {
            throw new IllegalArgumentException("Invalid vision pipeline binding");
        }
        return payload;
    }

    private static int samplingInterval(JSONObject root) {
        return root.getJSONObject("sampling").getIntValue("intervalSeconds", 5);
    }

    private static int maxFrames(JSONObject root) {
        return root.getJSONObject("sampling").getIntValue("maxFrames", 0);
    }

    private static boolean safe(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,128}"); }
    private static boolean sha(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
}
