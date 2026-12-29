package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.client.domain.task.TaskAttemptContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    @Test
    void validatesImmutableRuntimeBindingAndExecutesBoundPlan() {
        var plan = new OrchestrationCompiler().compile(GRAPH);
        var runtime = new VisionPipelineFrameRuntime(List.of(
            executor("zlm.getSnap"), executor("image.asset.store"), executor("yolo.person"),
            executor("event.reporter")));
        var handler = new VisionPipelineTaskHandler(new VisionFrameLoop(runtime), Optional.empty(), Optional.empty());
        JSONObject payload = payload(plan);
        assertDoesNotThrow(() -> handler.validate(new TaskCreateContext("USER", "owner_1", null, null, null), payload));
        assertDoesNotThrow(() -> handler.execute(new Context(), payload));
        payload.getJSONObject("orchestration").put("planSha256", "0".repeat(64));
        assertThrows(VisionRuntimeException.class, () -> handler.execute(new Context(), payload));
    }

    private static JSONObject payload(io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan plan) {
        return JSONObject.of("payloadVersion", 1, "runtimeMode", "CONTINUOUS", "planJson", GRAPH,
            "orchestration", JSONObject.of("releaseId", "release_1", "graphSha256", plan.graphSha256(),
                "planSha256", plan.planSha256()),
            "source", JSONObject.of("deviceId", "device_1", "channelId", "channel_1", "sourceMode", "DEVICE_CHANNEL"),
            "sampling", JSONObject.of("intervalSeconds", 5, "frameTtlSeconds", 900, "maxFrames", 1));
    }

    private static io.github.lunasaw.voglander.client.vision.VisionNodeExecutor executor(String kind) {
        return new io.github.lunasaw.voglander.client.vision.VisionNodeExecutor() {
            @Override public String kind() { return kind; }
            @Override public io.github.lunasaw.voglander.client.vision.VisionNodeResult execute(
                io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext context,
                io.github.lunasaw.voglander.client.vision.VisionNodeInput input) {
                return io.github.lunasaw.voglander.client.vision.VisionNodeResult.success(java.util.Map.of());
            }
        };
    }

    private static final class Context implements LongTaskContext {
        @Override public String taskId() { return "task_1"; }
        @Override public String executionId() { return "exec_1"; }
        @Override public int attempt() { return 1; }
        @Override public TaskCancellationToken cancellationToken() {
            return new TaskCancellationToken() {
                @Override public boolean isCancellationRequested() { return false; }
                @Override public void throwIfCancellationRequested() { }
            };
        }
        @Override public void reportProgress(long current, long total, String message) { }
        @Override public boolean heartbeat() { return true; }
    }
}
