package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class VisionFrameLoopTest {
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
    void preservesTheFailedNodeCodeThroughLiteFlow() {
        var runtime = new VisionPipelineFrameRuntime(List.of(
            new VisionNodeExecutor() {
                public String kind() { return "zlm.getSnap"; }
                public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
                    return VisionNodeResult.failure(VisionStableErrorCode.VISION_SOURCE_UNAVAILABLE, "no stream");
                }
            }, executor("image.asset.store", new ArrayList<>(), Map.of()),
            executor("yolo.person", new ArrayList<>(), Map.of()),
            executor("event.reporter", new ArrayList<>(), Map.of())));
        var plan = new OrchestrationCompiler().compile(GRAPH);
        var result = new VisionFrameLoop(runtime).run("task", "exec", 1, "device", "channel",
            "release", plan.graphSha256(), 1, plan);
        assertEquals(VisionFrameLoop.FrameOutcome.Status.FAILED, result.status());
        assertEquals(VisionStableErrorCode.VISION_SOURCE_UNAVAILABLE, result.errorCode());
        assertEquals(Map.of(), result.output());
    }

    @Test
    void transientFailuresRetryOnlyTheCurrentStageWithTheSameFrame() {
        var order = new ArrayList<String>();
        var ids = new java.util.HashSet<String>();
        var plan = new OrchestrationCompiler().compile(GRAPH);
        try (var runtime = new VisionPipelineFrameRuntime(List.of(
                retrying("zlm.getSnap", order, ids, VisionStableErrorCode.VISION_SOURCE_UNAVAILABLE, true),
                executor("image.asset.store", order, Map.of("imageAssetRef", "img_1")),
                retrying("yolo.person", order, ids, VisionStableErrorCode.VISION_PYTHON_WORKER_TIMEOUT, true),
                executor("event.reporter", order, Map.of("hasPerson", true))))) {
            var result = new VisionFrameLoop(runtime).run("task", "exec", 1, "device", "channel",
                "release", plan.graphSha256(), 1, plan);
            assertEquals(VisionFrameLoop.FrameOutcome.Status.COMPLETED, result.status());
            assertEquals(java.util.Set.of(result.frameId()), ids);
            assertEquals(List.of("zlm.getSnap", "zlm.getSnap", "image.asset.store",
                "yolo.person", "yolo.person", "event.reporter"), order);
        }
    }

    @Test
    void exhaustedAndPermanentErrorsNeverReachTheReporter() {
        var plan = new OrchestrationCompiler().compile(GRAPH);
        Map<VisionStableErrorCode, Integer> attempts = Map.of(
            VisionStableErrorCode.VISION_ASSET_READ_FAILED, 2, VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE, 2,
            VisionStableErrorCode.VISION_ASSET_NOT_READY, 1, VisionStableErrorCode.VISION_GRANT_EXPIRED, 1,
            VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID, 1, VisionStableErrorCode.VISION_PYTHON_PROTOCOL_INVALID, 1);
        attempts.forEach((error, count) -> {
            var order = new ArrayList<String>();
            try (var runtime = new VisionPipelineFrameRuntime(List.of(
                    executor("zlm.getSnap", order, Map.of()),
                    executor("image.asset.store", order, Map.of("imageAssetRef", "img_1")),
                    retrying("yolo.person", order, new java.util.HashSet<>(), error, false),
                    executor("event.reporter", order, Map.of())))) {
                var result = new VisionFrameLoop(runtime).run("task", "exec", 1, "device", "channel",
                    "release", plan.graphSha256(), 1, plan);
                assertEquals(error, result.errorCode());
                assertEquals(Map.of(), result.output());
                assertEquals(count, java.util.Collections.frequency(order, "yolo.person"));
                assertEquals(count + 2, order.size());
            }
        });
    }

    private static VisionNodeExecutor retrying(String kind, List<String> order, java.util.Set<String> frames,
        VisionStableErrorCode error, boolean recovers) {
        return new VisionNodeExecutor() {
            private int attempts;
            @Override public String kind() { return kind; }
            @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
                order.add(kind);
                frames.add(context.frameId());
                if ("yolo.person".equals(kind)) assertEquals("img_1", input.values().get("imageAssetRef"));
                if (++attempts == 1 || !recovers) return VisionNodeResult.failure(error, "failed");
                return VisionNodeResult.success(Map.of());
            }
        };
    }

    @Test
    void executesAllFourNodesThroughLiteFlowAndKeepsFrameIdentity() {
        List<String> order = new ArrayList<>();
        var runtime = new VisionPipelineFrameRuntime(List.of(
            executor("zlm.getSnap", order, Map.of("frame", "snap")),
            executor("image.asset.store", order, Map.of("imageAssetRef", "img_1")),
            executor("yolo.person", order, Map.of("hasPerson", true, "confidence", 0.9)),
            executor("event.reporter", order, Map.of("changed", true))));
        var loop = new VisionFrameLoop(runtime);
        var plan = new OrchestrationCompiler().compile(GRAPH);
        var first = loop.run("task_1", "exec_1", 1, "device_1", "channel_1", "release_1",
            plan.graphSha256(), 1, plan);
        assertEquals(VisionFrameLoop.FrameOutcome.Status.COMPLETED, first.status());
        assertNotNull(first.frameId());
        assertEquals(List.of("zlm.getSnap", "image.asset.store", "yolo.person", "event.reporter"), order);
        assertEquals(true, first.output().get("changed"));
    }

    @Test
    void skipsASecondFrameWhileTheFirstIsInFlight() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var runtime = new VisionPipelineFrameRuntime(List.of(
            new BlockingExecutor("zlm.getSnap", entered, release),
            executor("image.asset.store", new ArrayList<>(), Map.of()),
            executor("yolo.person", new ArrayList<>(), Map.of("hasPerson", false)),
            executor("event.reporter", new ArrayList<>(), Map.of())));
        var loop = new VisionFrameLoop(runtime);
        var plan = new OrchestrationCompiler().compile(GRAPH);
        var thread = new Thread(() -> loop.run("task_2", "exec_1", 1, "device_1", "channel_1", "release_1",
            plan.graphSha256(), 1, plan));
        thread.start();
        entered.await(2, TimeUnit.SECONDS);
        var skipped = loop.run("task_2", "exec_2", 1, "device_1", "channel_1", "release_1",
            plan.graphSha256(), 1, plan);
        assertEquals(VisionFrameLoop.FrameOutcome.Status.SKIPPED, skipped.status());
        assertEquals(VisionStableErrorCode.VISION_FRAME_BUSY, skipped.errorCode());
        release.countDown();
        thread.join(2000);
    }

    private static VisionNodeExecutor executor(String kind, List<String> order, Map<String, Object> output) {
        return new VisionNodeExecutor() {
            @Override public String kind() { return kind; }
            @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
                order.add(kind);
                return VisionNodeResult.success(output);
            }
        };
    }

    private record BlockingExecutor(String kind, CountDownLatch entered, CountDownLatch release)
        implements VisionNodeExecutor {
        @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
            entered.countDown();
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return VisionNodeResult.failure(VisionStableErrorCode.VISION_FRAME_BUSY, "interrupted");
            }
            return VisionNodeResult.success(Map.of("frame", "snap"));
        }
    }
}
