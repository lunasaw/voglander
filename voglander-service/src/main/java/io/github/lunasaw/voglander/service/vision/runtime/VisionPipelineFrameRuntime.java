package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionZlmSnapshotNodeExecutor.CapturedSnapshot;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.LiteFlowGraphExecutionEngine;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;

/** Adapts trusted platform node ports to a LiteFlow serial chain. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionPipelineFrameRuntime implements AutoCloseable {
    private final LiteFlowGraphExecutionEngine engine;

    private final VisionInvocationHistory history;

    public VisionPipelineFrameRuntime(List<VisionNodeExecutor> executors) {
        this(executors, null);
    }

    @Autowired
    public VisionPipelineFrameRuntime(List<VisionNodeExecutor> executors,
                                      @org.springframework.lang.Nullable VisionPluginOperations operations) {
        this.history = operations == null ? null : operations.observations();
        Map<NodeKind, LiteFlowGraphExecutionEngine.NodeInvoker> invokers = new EnumMap<>(NodeKind.class);
        for (VisionNodeExecutor executor : executors == null ? List.<VisionNodeExecutor>of() : executors) {
            NodeKind kind = NodeKind.resolve(executor.kind()).orElseThrow(() ->
                new IllegalArgumentException("Unsupported vision node executor: " + executor.kind()));
            if (invokers.put(kind, invocation -> invoke(executor, invocation)) != null) {
                throw new IllegalStateException("Duplicate vision node executor: " + kind.wireName());
            }
        }
        this.engine = new LiteFlowGraphExecutionEngine(invokers);
    }

    public VisionPipelineFrameRuntime(Map<NodeKind, LiteFlowGraphExecutionEngine.NodeInvoker> invokers) {
        this.engine = new LiteFlowGraphExecutionEngine(invokers);
        this.history = null;
    }

    public FrameResult execute(CompiledExecutionPlan plan, VisionNodeExecutionContext context) {
        return execute(plan, context, FrameControl.NONE);
    }

    /** Platform callbacks never cross the plugin boundary. */
    interface FrameControl {
        FrameControl NONE = new FrameControl() { };
        default void checkActive() { }
        default void pollWhileWaiting() { checkActive(); }
        default String readyAsset() { return null; }
        default int frameTtlSeconds() { return 900; }
        default java.time.Instant observedAt(java.time.Clock clock) { return clock.instant(); }
        default void checkpoint(String frame, String node, String asset) { }
    }

    FrameResult execute(CompiledExecutionPlan plan, VisionNodeExecutionContext context, FrameControl control) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(context, "context");
        LiteFlowGraphExecutionEngine.ExecutionResult output;
        try {
            output = engine.execute(plan, new FrameNodeValue(context, Map.of(), control));
        } catch (RuntimeException failure) {
            if (history != null) history.blocked(context, plan.nodes());
            throw failure;
        }
        FrameNodeValue value = output.output() instanceof FrameNodeValue frame ? frame
            : new FrameNodeValue(context, output.output(), control);
        Map<String, Object> finalOutput = value.values() instanceof Map<?, ?> map
            ? map.entrySet().stream().collect(java.util.stream.Collectors.toMap(
                entry -> String.valueOf(entry.getKey()), Map.Entry::getValue))
            : Map.of("value", value.values());
        return new FrameResult(value.context(), finalOutput, output.nodeOutputs());
    }

    private Object invoke(VisionNodeExecutor executor, LiteFlowGraphExecutionEngine.NodeInvocation invocation) {
        FrameNodeValue previous = invocation.input() instanceof FrameNodeValue frame
            ? frame : new FrameNodeValue(null, invocation.input(), FrameControl.NONE);
        Map<String, Object> inputValues = new java.util.LinkedHashMap<>();
        if (previous.values() instanceof Map<?, ?> map) {
            map.forEach((key, value) -> inputValues.put(String.valueOf(key), value));
        } else {
            inputValues.put("value", previous.values());
        }
        var control = previous.control();
        try {
            control.checkActive();
        } catch (RuntimeException failure) {
            if (inputValues.get("snapshot") instanceof CapturedSnapshot captured) captured.close();
            throw failure;
        }
        var kind = invocation.node().kind();
        String ready = control.readyAsset();
        if (ready != null && (kind == NodeKind.ZLM_GET_SNAP || kind == NodeKind.IMAGE_ASSET_STORE) && history != null) {
            history.reused(previous.context(), invocation.node());
        }
        if (ready != null && kind == NodeKind.ZLM_GET_SNAP) return previous;
        if (ready != null && kind == NodeKind.IMAGE_ASSET_STORE) {
            var grant = new ImageAccessGrant(ready, "grant_" + java.util.UUID.randomUUID(),
                java.time.Instant.now().plusSeconds(Math.min(60, control.frameTtlSeconds())), previous.context().fencingToken());
            return new FrameNodeValue(previous.context(), Map.of("imageAssetRef", ready, "grant", grant), control);
        }
        Map<String, Object> config = com.alibaba.fastjson2.JSON.parseObject(invocation.node().configJson());
        var input = new VisionNodeInput(inputValues, config);
        java.util.function.Supplier<VisionNodeResult> call =
            () -> executor.execute(previous.context(), input, control::pollWhileWaiting);
        var first = history == null ? null : history.observe(previous.context(), invocation.node(), input, null, call);
        VisionNodeResult result = first == null ? call.get() : first.result();
        // A transient failure may retry this step once, never the entire chain or an event side effect.
        if (!result.success() && retryable(kind, result.errorCode()) && !Thread.currentThread().isInterrupted()) {
            control.checkActive();
            result = first == null ? call.get()
                : history.observe(previous.context(), invocation.node(), input, first.id(), call).result();
        }
        if (!result.success()) {
            throw new VisionRuntimeException(result.errorCode(), result.diagnostic());
        }
        if (kind == NodeKind.IMAGE_ASSET_STORE && control != FrameControl.NONE) {
            if (!(result.output().get("imageAssetRef") instanceof String ref)) {
                throw new VisionRuntimeException(VisionStableErrorCode.VISION_IMAGE_ASSET_FAILED);
            }
            control.checkActive();
            control.checkpoint(previous.context().frameId(), invocation.node().id(), ref);
        }
        return new FrameNodeValue(previous.context(), result.output(), control);
    }

    private static boolean retryable(NodeKind kind, VisionStableErrorCode error) {
        return switch (kind) {
            case ZLM_GET_SNAP -> error == VisionStableErrorCode.VISION_SOURCE_UNAVAILABLE;
            case YOLO_PERSON -> error == VisionStableErrorCode.VISION_ASSET_READ_FAILED
                || error == VisionStableErrorCode.VISION_PYTHON_WORKER_TIMEOUT
                || error == VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE;
            default -> false;
        };
    }

    public record FrameResult(VisionNodeExecutionContext context, Map<String, Object> output,
                              Map<String, Object> nodeOutputs) {
        public FrameResult {
            output = output == null ? Map.of() : Map.copyOf(output);
            nodeOutputs = nodeOutputs == null ? Map.of() : Map.copyOf(nodeOutputs);
        }
    }

    private record FrameNodeValue(VisionNodeExecutionContext context, Object values, FrameControl control) { }

    @Override public void close() { engine.close(); }
}
