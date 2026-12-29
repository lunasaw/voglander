package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Instant;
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
        "source", "sampling", "planJson", "plugin");
    private final VisionFrameLoop frameLoop;
    private final VisionContinuousScheduler scheduler;
    private final Optional<VisionOrchestrationReleaseResolver> releases;
    private final Optional<VisionPipelineStateManager> stateManager;
    private final OrchestrationCompiler compiler = new OrchestrationCompiler();
    private final VisionPipelineBindings bindings;
    private final VisionPipelineExecutionManager executions;

    @Autowired
    VisionPipelineTaskHandler(VisionFrameLoop frameLoop, VisionReleaseService releases,
        VisionPipelineStateManager state, VisionPipelineBindings bindings, VisionPipelineExecutionManager executions) {
        this.frameLoop = frameLoop;
        this.releases = Optional.of(releases);
        this.stateManager = Optional.of(state);
        this.scheduler = new VisionContinuousScheduler();
        this.bindings = bindings;
        this.executions = executions;
    }

    /** Isolated component harness. Spring always uses the durable constructor above. */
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
        this.bindings = null;
        this.executions = null;
    }

    @Override public String taskType() { return TYPE; }
    @Override public int payloadVersion() { return PAYLOAD_VERSION; }
    @Override public TaskCapabilities capabilities() { return new TaskCapabilities(true, true, false, true, false); }

    @Override public void validate(TaskCreateContext context, JSONObject payload) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            throw new IllegalArgumentException("vision pipeline owner is required");
        }
        var root = parse(payload);
        if (bindings != null) {
            if (!"USER".equals(context.ownerType()) || !"CAMERA".equals(context.subjectType())
                || !root.getJSONObject("source").getString("channelId").equals(context.subjectId())) {
                throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
            }
            bindings.verify(context.ownerId(), root);
        }
    }

    @Override public TaskExecutionResult execute(LongTaskContext context, JSONObject payload) {
        if (context == null) throw new IllegalArgumentException("task context is required");
        JSONObject root = parse(payload);
        if (!context.heartbeat()) throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
        var claim = new Claim(context.taskId(), context.executionId(), context.attempt(),
            context.scheduleVersion(), context.claimToken());
        try {
            Session session = executions == null ? null : executions.start(claim);
            return run(context, root, claim, session);
        } catch (VisionPipelineExecutionManager.LostClaim failure) {
            context.cancellationToken().throwIfCancellationRequested();
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
        } finally {
            frameLoop.release(context.taskId());
        }
    }

    private TaskExecutionResult run(LongTaskContext context, JSONObject root, Claim claim, Session session) {
        int limit = maxFrames(root);
        long base = Math.max(context.initialProgress(), session == null ? 0L : session.frameCount());
        if (limit > 0 && base >= limit) {
            var summary = JSONObject.of("frames", base, "status", "COMPLETED");
            return new TaskExecutionResult(new TaskResultReference("VISION_PIPELINE_FRAME", context.executionId()),
                summary, summary, null);
        }
        int remaining = limit == 0 ? 0 : Math.toIntExact(limit - base);
        var schedule = scheduler.run(samplingInterval(root), remaining,
            context::heartbeat, context.cancellationToken(), context::isPaused, context.leaseRefreshInterval(),
            frame -> runFrame(context, root, claim, session, frame), frame -> {
                long current = Math.addExact(base, frame);
                context.reportProgress(current, 0, "vision frame " + current);
            });
        var outcome = schedule.lastOutcome();
        JSONObject summary = JSONObject.of("frameId", outcome.frameId(), "frames", base + schedule.frames(),
            "status", outcome.status().name(),
            "health", outcome.health().name(), "errorCode", outcome.errorCode() == null ? null : outcome.errorCode().name(),
            "output", outcome.output());
        return new TaskExecutionResult(new TaskResultReference("VISION_PIPELINE_FRAME", outcome.frameId() == null
            ? context.executionId() : outcome.frameId()), summary, summary, null);
    }

    private VisionFrameLoop.FrameOutcome runFrame(LongTaskContext context, JSONObject root, Claim claim,
        Session session, int frame) {
        var source = root.getJSONObject("source");
        var ref = root.getJSONObject("orchestration");
        var releaseId = ref.getString("releaseId");
        String graphSha = ref.getString("graphSha256");
        String planSha = ref.getString("planSha256");
        CompiledExecutionPlan plan;
        if (session != null) {
            try {
                var checked = bindings.verify(session.binding().owner(), root);
                if (!checked.binding().equals(session.binding())) {
                    throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
                }
                plan = checked.plan();
            } catch (VisionRuntimeException blocked) {
                executions.finish(claim, null, blocked.code().name(), true);
                throw blocked;
            }
        } else {
            plan = resolvePlan(root, releaseId, graphSha, planSha);
        }
        Recovery recovery = frame == 0 && session != null ? session.recovery() : null;
        var control = session == null ? VisionPipelineFrameRuntime.FrameControl.NONE
            : new VisionPipelineFrameRuntime.FrameControl() {
                @Override public void checkActive() {
                    context.cancellationToken().throwIfCancellationRequested();
                    if (!context.heartbeat()) {
                        throw new VisionRuntimeException(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE);
                    }
                }

                @Override public String readyAsset() { return recovery == null ? null : recovery.assetId(); }
                @Override public int frameTtlSeconds() { return session.binding().frameTtlSeconds(); }
                @Override public Instant observedAt(java.time.Clock clock) {
                    return recovery == null ? clock.instant()
                        : recovery.observedAt().atZone(java.time.ZoneId.systemDefault()).toInstant();
                }

                @Override public void checkpoint(String id, String node, String asset) {
                    executions.ready(claim, id, node, asset, planSha);
                }
            };
        var outcome = frameLoop.run(context.taskId(), context.executionId(), context.attempt(),
            source.getString("deviceId"), source.getString("channelId"), releaseId, graphSha, claim.attempt(),
            plan, recovery == null ? null : recovery.frameId(), control);
        context.cancellationToken().throwIfCancellationRequested();
        if (outcome.errorCode() == VisionStableErrorCode.VISION_FENCING_TOKEN_STALE) {
            throw new VisionRuntimeException(outcome.errorCode());
        }
        try {
            persistPresence(context, claim.attempt(), plan.nodes().get(plan.nodes().size() - 1).id(), outcome);
        } catch (VisionRuntimeException failure) {
            if (failure.code() == VisionStableErrorCode.VISION_FENCING_TOKEN_STALE) {
                context.cancellationToken().throwIfCancellationRequested();
                throw failure;
            }
            outcome = VisionFrameLoop.FrameOutcome.failed(outcome.frameId(), failure.code(),
                VisionFrameLoop.VisionRuntimeHealth.DEGRADED);
        } catch (RuntimeException failure) {
            outcome = VisionFrameLoop.FrameOutcome.failed(outcome.frameId(),
                VisionStableErrorCode.VISION_EVENT_OUTBOX_FAILED, VisionFrameLoop.VisionRuntimeHealth.DEGRADED);
        }
        if (session != null) {
            executions.finish(claim, outcome.frameId(), outcome.errorCode() == null ? null : outcome.errorCode().name(), false);
        }
        return outcome;
    }

    private void persistPresence(LongTaskContext context, long fence, String reporter, VisionFrameLoop.FrameOutcome outcome) {
        if (outcome.status() != VisionFrameLoop.FrameOutcome.Status.COMPLETED || stateManager.isEmpty()) return;
        Object value = outcome.output().get("hasPerson");
        Object asset = outcome.output().get("imageAssetRef");
        if (!(value instanceof Boolean hasPerson) || !(asset instanceof String imageAssetRef)) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID);
        }
        VisionPipelineStateManager manager = stateManager.get();
        VisionPipelineState current = manager.current(context.taskId(), reporter, "personPresence");
        VisionStateMutationCommand command = VisionStateMutationCommand.person(context.taskId(), reporter,
            outcome.frameId(), hasPerson, current.version(), fence, imageAssetRef, Instant.parse((String) outcome.output().get("observedAt")));
        Instant now = Instant.now();
        var mutation = manager.apply(command, new VisionPipelineRuntimeContext(VisionReleaseService.SITE, context.executionId(), context.attempt(),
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
