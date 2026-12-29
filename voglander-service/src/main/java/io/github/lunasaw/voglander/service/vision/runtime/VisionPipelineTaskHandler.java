package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Instant;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineStateManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Session;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Recovery;

/** Runs a serial frame loop on one durable business task claim. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionPipelineTaskHandler implements LongTaskHandler {
    public static final String TYPE = "VISION_PIPELINE";
    private static final int PAYLOAD_VERSION = 1;
    private static final Set<String> ROOT_FIELDS = Set.of("payloadVersion", "runtimeMode", "orchestration",
        "source", "sampling", "plugin");
    private final VisionFrameLoop frameLoop;
    private final VisionContinuousScheduler scheduler = new VisionContinuousScheduler();
    private final VisionPipelineStateManager stateManager;
    private final VisionPipelineBindings bindings;
    private final VisionPipelineExecutionManager executions;

    VisionPipelineTaskHandler(VisionFrameLoop frameLoop, VisionPipelineStateManager state,
        VisionPipelineBindings bindings, VisionPipelineExecutionManager executions) {
        this.frameLoop = frameLoop;
        this.stateManager = state;
        this.bindings = bindings;
        this.executions = executions;
    }

    @Override public String taskType() { return TYPE; }
    @Override public int payloadVersion() { return PAYLOAD_VERSION; }
    @Override public TaskCapabilities capabilities() { return new TaskCapabilities(true, true, false, true, false); }

    @Override public void validate(TaskCreateContext context, JSONObject payload) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            throw new IllegalArgumentException("vision pipeline owner is required");
        }
        var root = parse(payload);
        if (!"USER".equals(context.ownerType()) || !"CAMERA".equals(context.subjectType())
            || !root.getJSONObject("source").getString("channelId").equals(context.subjectId())) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
        }
        bindings.verify(context.ownerId(), root);
    }

    @Override public TaskExecutionResult execute(LongTaskContext context, JSONObject payload) {
        if (context == null) throw new IllegalArgumentException("task context is required");
        JSONObject root = parse(payload);
        var claim = new Claim(context.taskId(), context.executionId(), context.attempt(),
            context.scheduleVersion(), context.claimToken());
        try {
            context.cancellationToken().throwIfCancellationRequested();
            Session session = executions.start(claim);
            try {
                return run(context, root, claim, session);
            } catch (VisionRuntimeException failure) {
                // Per-frame failures have already been handled by runFrame. Stale claims may not write.
                if (failure.code() != VisionStableErrorCode.VISION_FENCING_TOKEN_STALE) {
                    context.cancellationToken().throwIfCancellationRequested();
                    executions.finish(claim, null, failure.code().name(), true);
                }
                throw failure;
            }
        } catch (VisionPipelineExecutionManager.LostClaim failure) {
            context.cancellationToken().throwIfCancellationRequested();
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
        } finally {
            frameLoop.release(context.taskId());
        }
    }

    private boolean renew(LongTaskContext context, Claim claim) {
        context.cancellationToken().throwIfCancellationRequested();
        if (context.heartbeat()) return true;
        context.cancellationToken().throwIfCancellationRequested();
        throw new VisionRuntimeException(executions.accessRevoked(claim)
            ? VisionStableErrorCode.VISION_TASK_BLOCKED : VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
    }

    private TaskExecutionResult run(LongTaskContext context, JSONObject root, Claim claim, Session session) {
        int limit = maxFrames(root);
        long initial = context.initialProgress();
        long base = Math.max(initial, session.frameCount());
        boolean complete = limit > 0 && base >= limit;
        // A prior attempt can lose its lease after committing a frame and before reporting it.
        if (complete || base > initial) renew(context, claim);
        if (base > initial) reportFrame(context, base);
        if (complete) {
            var summary = JSONObject.of("frames", base, "status", "COMPLETED");
            return new TaskExecutionResult(new TaskResultReference("VISION_PIPELINE_FRAME", context.executionId()),
                summary, summary, null);
        }
        int remaining = limit == 0 ? 0 : Math.toIntExact(limit - base);
        var schedule = scheduler.run(samplingInterval(root), remaining,
            () -> renew(context, claim), context.cancellationToken(), context::isPaused, context.leaseRefreshInterval(),
            frame -> runFrame(context, root, claim, session, frame),
            frame -> reportFrame(context, Math.addExact(base, frame)));
        var outcome = schedule.lastOutcome();
        JSONObject summary = JSONObject.of("frameId", outcome.frameId(), "frames", base + schedule.frames(),
            "status", outcome.status().name(),
            "health", outcome.health().name(), "errorCode", outcome.errorCode() == null ? null : outcome.errorCode().name(),
            "output", outcome.output());
        return new TaskExecutionResult(new TaskResultReference("VISION_PIPELINE_FRAME", outcome.frameId() == null
            ? context.executionId() : outcome.frameId()), summary, summary, null);
    }

    private static void reportFrame(LongTaskContext context, long current) {
        context.reportProgress(current, 0, "vision frame " + current);
    }

    private VisionFrameLoop.FrameOutcome runFrame(LongTaskContext context, JSONObject root, Claim claim,
        Session session, int frame) {
        var source = root.getJSONObject("source");
        var ref = root.getJSONObject("orchestration");
        var releaseId = ref.getString("releaseId");
        String graphSha = ref.getString("graphSha256");
        String planSha = ref.getString("planSha256");
        var checked = bindings.verify(session.binding().owner(), root);
        if (!checked.binding().equals(session.binding())) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
        }
        CompiledExecutionPlan plan = checked.plan();
        Recovery recovery = frame == 0 ? session.recovery() : null;
        var control = new VisionPipelineFrameRuntime.FrameControl() {
            private long nextRefresh;

            @Override public void checkActive() {
                renew(context, claim);
                nextRefresh = System.nanoTime() + context.leaseRefreshInterval().toNanos();
            }

            @Override public void pollWhileWaiting() {
                // Poll cancellation promptly without turning every socket poll into a database write.
                if (System.nanoTime() - nextRefresh >= 0) checkActive();
                else context.cancellationToken().throwIfCancellationRequested();
            }

            @Override public String readyAsset() { return recovery == null ? null : recovery.assetId(); }
            @Override public int frameTtlSeconds() { return session.binding().frameTtlSeconds(); }
            @Override public Instant observedAt(java.time.Clock clock) {
                return recovery == null ? clock.instant()
                    : recovery.observedAt().atZone(java.time.ZoneId.systemDefault()).toInstant();
            }

            @Override public void checkpoint(String id, String node, String asset) {
                try {
                    executions.ready(claim, id, node, asset, planSha);
                } catch (VisionPipelineExecutionManager.AccessRevoked revoked) {
                    throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
                }
            }
        };
        var outcome = frameLoop.run(context.taskId(), context.executionId(), context.attempt(),
            source.getString("deviceId"), source.getString("channelId"), releaseId, graphSha, claim.attempt(),
            plan, recovery == null ? null : recovery.frameId(), control);
        context.cancellationToken().throwIfCancellationRequested();
        if (outcome.errorCode() == VisionStableErrorCode.VISION_FENCING_TOKEN_STALE
            || outcome.errorCode() == VisionStableErrorCode.VISION_TASK_BLOCKED) {
            throw new VisionRuntimeException(outcome.errorCode());
        }
        try {
            persistPresence(context, claim.attempt(), plan.nodes().get(plan.nodes().size() - 1).id(), outcome);
        } catch (VisionRuntimeException failure) {
            if (failure.code() == VisionStableErrorCode.VISION_FENCING_TOKEN_STALE
                || failure.code() == VisionStableErrorCode.VISION_TASK_BLOCKED) {
                context.cancellationToken().throwIfCancellationRequested();
                throw failure;
            }
            outcome = VisionFrameLoop.FrameOutcome.failed(outcome.frameId(), failure.code(),
                VisionFrameLoop.VisionRuntimeHealth.DEGRADED);
        } catch (RuntimeException failure) {
            outcome = VisionFrameLoop.FrameOutcome.failed(outcome.frameId(),
                VisionStableErrorCode.VISION_EVENT_OUTBOX_FAILED, VisionFrameLoop.VisionRuntimeHealth.DEGRADED);
        }
        executions.finish(claim, outcome.frameId(), outcome.errorCode() == null ? null : outcome.errorCode().name(), false);
        return outcome;
    }

    private void persistPresence(LongTaskContext context, long fence, String reporter, VisionFrameLoop.FrameOutcome outcome) {
        if (outcome.status() != VisionFrameLoop.FrameOutcome.Status.COMPLETED) return;
        Object value = outcome.output().get("hasPerson");
        Object asset = outcome.output().get("imageAssetRef");
        if (!(value instanceof Boolean hasPerson) || !(asset instanceof String imageAssetRef)) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID);
        }
        VisionPipelineState current = stateManager.current(context.taskId(), reporter, "personPresence");
        VisionStateMutationCommand command = VisionStateMutationCommand.person(context.taskId(), reporter,
            outcome.frameId(), hasPerson, current.version(), fence, imageAssetRef, Instant.parse((String) outcome.output().get("observedAt")));
        Instant now = Instant.now();
        var mutation = stateManager.apply(command, new VisionPipelineRuntimeContext(VisionReleaseService.SITE, context.executionId(), context.attempt(),
            outcome.frameId(), context.claimToken(), context.scheduleVersion(), now));
        if (!mutation.accepted()) {
            throw new VisionRuntimeException(switch (mutation.errorCode()) {
                case LEASE_EXPIRED, STALE_FENCING_TOKEN -> VisionStableErrorCode.VISION_FENCING_TOKEN_STALE;
                case TASK_BLOCKED -> VisionStableErrorCode.VISION_TASK_BLOCKED;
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

    private static JSONObject parse(JSONObject payload) {
        if (payload == null || !ROOT_FIELDS.equals(payload.keySet()) || !(payload.get("plugin") instanceof java.util.Map<?, ?>)
            || payload.getIntValue("payloadVersion") != PAYLOAD_VERSION
            || !"CONTINUOUS".equals(payload.getString("runtimeMode"))) {
            throw new IllegalArgumentException("Invalid vision pipeline payload");
        }
        JSONObject orchestration = payload.getJSONObject("orchestration");
        JSONObject source = payload.getJSONObject("source");
        JSONObject sampling = payload.getJSONObject("sampling");
        if (orchestration == null || source == null || sampling == null
            || !Set.of("releaseId", "graphSha256", "planSha256").containsAll(orchestration.keySet())
            || !Set.of("deviceId", "channelId", "sourceMode").containsAll(source.keySet())
            || !Set.of("intervalSeconds", "frameTtlSeconds", "maxFrames").containsAll(sampling.keySet())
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
