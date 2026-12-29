package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BiFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Binding;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Recovery;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Session;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineStateManager;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VisionPipelineTaskHandlerTest {
    private static final String GRAPH = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"presence","revision":1,
         "displayName":"Presence","entryNode":"snap","exitNodes":["report"],
         "nodes":[{"id":"report","kind":"event.reporter"},{"id":"person","kind":"yolo.person"},
         {"id":"snap","kind":"zlm.getSnap"},{"id":"asset","kind":"image.asset.store"}],
         "edges":[{"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
         {"from":"asset","to":"person","fromPort":"image","toPort":"image"},
         {"from":"person","to":"report","fromPort":"result","toPort":"result"}]}
        """;

    private static final Claim CLAIM = new Claim("task_1", "exec_1", 2, 4, "lease");
    private final VisionPipelineStateManager states = mock(VisionPipelineStateManager.class);
    private final VisionPipelineExecutionManager executions = mock(VisionPipelineExecutionManager.class);
    private final VisionPipelineBindings bindings = mock(VisionPipelineBindings.class);
    private final Context context = new Context();
    private final List<String> calls = new ArrayList<>();
    private final List<VisionNodeExecutionContext> detections = new ArrayList<>();
    private VisionPipelineFrameRuntime runtime;
    private VisionPipelineTaskHandler handler;
    private Binding binding;
    private JSONObject payload;
    private boolean cancelAfterStore;

    @BeforeEach
    void configure() {
        var plan = new OrchestrationCompiler().compile(GRAPH);
        binding = new Binding("17", "presence", "release_1", plan.graphSha256(), plan.planSha256(),
            "device_1", "channel_1", "DEVICE_CHANNEL", 5, 43);
        var plugin = JSONObject.of("pluginInstanceId", "instance_1");
        payload = JSONObject.of("payloadVersion", 1, "runtimeMode", "CONTINUOUS", "plugin", plugin,
            "orchestration", JSONObject.of("releaseId", binding.release(), "graphSha256", binding.graphSha(),
                "planSha256", binding.planSha()),
            "source", JSONObject.of("deviceId", binding.device(), "channelId", binding.channel(), "sourceMode", binding.mode()),
            "sampling", JSONObject.of("intervalSeconds", 5, "frameTtlSeconds", 43, "maxFrames", 1));
        when(bindings.verify("17", payload)).thenReturn(new VisionPipelineBindings.Checked(binding, "device", "channel", plan, plugin));
        when(executions.start(CLAIM)).thenReturn(new Session(binding, null, 0));
        var before = VisionPipelineState.unknown(CLAIM.taskId(), "report", "personPresence");
        when(states.current(CLAIM.taskId(), "report", "personPresence")).thenReturn(before);
        when(states.apply(any(), any())).thenReturn(new VisionStateMutationResult(
            VisionStateMutationResult.Status.BASELINED, before, null, null));
        runtime = new VisionPipelineFrameRuntime(List.of(
            node("zlm.getSnap", (ctx, input) -> VisionNodeResult.success(Map.of())),
            node("image.asset.store", (ctx, input) -> {
                context.cancelled = cancelAfterStore;
                return VisionNodeResult.success(Map.of("imageAssetRef", "asset_new"));
            }),
            node("yolo.person", (ctx, input) -> {
                detections.add(ctx);
                if (input.values().get("grant") instanceof ImageAccessGrant grant) {
                    assertEquals(ctx.fencingToken(), grant.fencingToken());
                    assertEquals(input.values().get("imageAssetRef"), grant.imageAssetRef());
                }
                return VisionNodeResult.success(Map.of("hasPerson", true, "imageAssetRef",
                    input.values().get("imageAssetRef"), "observedAt", ctx.observedAt().toString()));
            }),
            node("event.reporter", (ctx, input) -> VisionNodeResult.success(input.values()))));
        handler = new VisionPipelineTaskHandler(new VisionFrameLoop(runtime), states, bindings, executions);
    }

    @AfterEach
    void close() {
        runtime.close();
    }

    @Test
    void validatesImmutableRuntimeBindingAndExecutesBoundPlan() {
        handler.validate(new TaskCreateContext("USER", "17", null, "CAMERA", "channel_1"), payload);
        var summary = handler.execute(context, payload).resultSummary();
        assertEquals(List.of("zlm.getSnap", "image.asset.store", "yolo.person", "event.reporter"), calls);
        assertEquals("HEALTHY", summary.getString("health"));
        assertEquals(43, detections.get(0).frameTtlSeconds());
        assertEquals(2, detections.get(0).fencingToken());
        String frame = summary.getString("frameId");
        verify(executions).ready(CLAIM, frame, "asset", "asset_new", binding.planSha());
        verify(states).apply(argThat(cmd -> cmd.fencingToken() == 2 && cmd.observed()),
            argThat(ctx -> ctx.scheduleVersion() == 4 && frame.equals(ctx.frameId()) && "lease".equals(ctx.claimToken())));
        verify(executions).finish(CLAIM, frame, null, false);
        verify(bindings, times(2)).verify("17", payload);
        payload.put("planJson", GRAPH);
        assertThrows(IllegalArgumentException.class, () -> handler.execute(context, payload));
        verify(executions, times(1)).start(CLAIM);
    }

    @Test
    void resumesCheckpointWithTheOriginalFrameAndFreshGrantWithoutAnotherSnapshot() {
        var time = Instant.parse("2026-01-02T03:04:05Z");
        var recovery = new Recovery("frame_kept", "asset_kept", LocalDateTime.ofInstant(time, ZoneId.systemDefault()));
        when(executions.start(CLAIM)).thenReturn(new Session(binding, recovery, 0));
        var summary = handler.execute(context, payload).resultSummary();
        assertEquals(List.of("yolo.person", "event.reporter"), calls);
        assertEquals("frame_kept", summary.getString("frameId"));
        assertEquals(time, detections.get(0).observedAt());
        assertEquals("asset_kept", summary.getJSONObject("output").getString("imageAssetRef"));
        verify(executions, never()).ready(any(), any(), any(), any(), any());
        verify(executions).finish(CLAIM, "frame_kept", null, false);
    }

    @Test
    void changedPlanOrRevocationBlocksBeforeCapture() {
        when(bindings.verify("17", payload)).thenThrow(new VisionRuntimeException(
            VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH));
        var failure = assertThrows(VisionRuntimeException.class, () -> handler.execute(context, payload));
        assertEquals(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH, failure.code());
        assertTrue(calls.isEmpty());
        verify(executions).finish(CLAIM, null, failure.code().name(), true);
        verifyNoInteractions(states);
    }

    @Test
    void cancellationWhileStoringDiscardsTheInFlightFrameBeforeCheckpoint() {
        cancelAfterStore = true;
        assertThrows(CancellationException.class, () -> handler.execute(context, payload));
        assertEquals(List.of("zlm.getSnap", "image.asset.store"), calls);
        verify(executions, never()).ready(any(), any(), any(), any(), any());
        verify(executions, never()).finish(any(), any(), any(), anyBoolean());
        verifyNoInteractions(states);
    }

    private VisionNodeExecutor node(String kind, BiFunction<VisionNodeExecutionContext, VisionNodeInput, VisionNodeResult> action) {
        return new VisionNodeExecutor() {
            @Override public String kind() { return kind; }
            @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
                calls.add(kind);
                return action.apply(context, input);
            }
        };
    }

    private static final class Context implements LongTaskContext, TaskCancellationToken {
        private boolean cancelled;
        @Override public String taskId() { return CLAIM.taskId(); }
        @Override public String executionId() { return CLAIM.executionId(); }
        @Override public int attempt() { return CLAIM.attempt(); }
        @Override public long scheduleVersion() { return CLAIM.scheduleVersion(); }
        @Override public String claimToken() { return CLAIM.token(); }
        @Override public TaskCancellationToken cancellationToken() { return this; }
        @Override public boolean isCancellationRequested() { return cancelled; }
        @Override public void throwIfCancellationRequested() { if (cancelled) throw new CancellationException(); }
        @Override public void reportProgress(long current, long total, String message) { }
        @Override public boolean heartbeat() { return true; }
    }
}
