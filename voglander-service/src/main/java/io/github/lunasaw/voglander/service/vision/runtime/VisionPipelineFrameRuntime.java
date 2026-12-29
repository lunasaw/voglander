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
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.LiteFlowGraphExecutionEngine;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;

/** Adapts the four platform node ports to a LiteFlow serial chain. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionPipelineFrameRuntime {
    private final LiteFlowGraphExecutionEngine engine;

    @Autowired
    public VisionPipelineFrameRuntime(List<VisionNodeExecutor> executors) {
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
    }

    public FrameResult execute(CompiledExecutionPlan plan, VisionNodeExecutionContext context) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(context, "context");
        var output = engine.execute(plan, new FrameNodeValue(context, Map.of()));
        FrameNodeValue value = output.output() instanceof FrameNodeValue frame ? frame
            : new FrameNodeValue(context, output.output());
        Map<String, Object> finalOutput = value.values() instanceof Map<?, ?> map
            ? map.entrySet().stream().collect(java.util.stream.Collectors.toMap(
                entry -> String.valueOf(entry.getKey()), Map.Entry::getValue))
            : Map.of("value", value.values());
        return new FrameResult(value.context(), finalOutput, output.nodeOutputs());
    }

    private static Object invoke(VisionNodeExecutor executor, LiteFlowGraphExecutionEngine.NodeInvocation invocation) {
        FrameNodeValue previous = invocation.input() instanceof FrameNodeValue frame
            ? frame : new FrameNodeValue(null, invocation.input());
        Map<String, Object> inputValues = new java.util.LinkedHashMap<>();
        if (previous.values() instanceof Map<?, ?> map) {
            map.forEach((key, value) -> inputValues.put(String.valueOf(key), value));
        } else {
            inputValues.put("value", previous.values());
        }
        Map<String, Object> config = com.alibaba.fastjson2.JSON.parseObject(invocation.node().configJson());
        VisionNodeResult result = executor.execute(previous.context(), new VisionNodeInput(inputValues, config));
        if (!result.success()) {
            throw new VisionRuntimeException(result.errorCode(), result.diagnostic());
        }
        return new FrameNodeValue(previous.context(), result.output());
    }

    public record FrameResult(VisionNodeExecutionContext context, Map<String, Object> output,
                              Map<String, Object> nodeOutputs) {
        public FrameResult {
            output = output == null ? Map.of() : Map.copyOf(output);
            nodeOutputs = nodeOutputs == null ? Map.of() : Map.copyOf(nodeOutputs);
        }
    }

    private record FrameNodeValue(VisionNodeExecutionContext context, Object values) { }
}
