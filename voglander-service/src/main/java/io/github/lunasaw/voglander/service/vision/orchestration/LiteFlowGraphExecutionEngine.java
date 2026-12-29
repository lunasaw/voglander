package io.github.lunasaw.voglander.service.vision.orchestration;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * LiteFlow boundary for the POC. The graph contract stays independent of the engine API, so a real LiteFlow
 * starter can replace this adapter without changing plugin manifests or task facts. The initial adapter intentionally
 * exposes only a serial dynamic chain.
 */
public final class LiteFlowGraphExecutionEngine {
    private final Map<NodeKind, NodeInvoker> invokers = new EnumMap<>(NodeKind.class);

    public LiteFlowGraphExecutionEngine(Map<NodeKind, NodeInvoker> invokers) {
        if (invokers != null) this.invokers.putAll(invokers);
    }

    public ExecutionResult execute(CompiledExecutionPlan plan, Object initialInput) {
        Objects.requireNonNull(plan, "plan");
        Object value = initialInput;
        Map<String, Object> outputs = new java.util.LinkedHashMap<>();
        for (OrchestrationGraph.Node node : plan.nodes()) {
            NodeInvoker invoker = invokers.get(node.kind());
            if (invoker == null) throw new IllegalStateException("No executor for " + node.kind().wireName());
            value = invoker.invoke(new NodeInvocation(plan.chainId(), node, value, Map.copyOf(outputs)));
            outputs.put(node.id(), value);
        }
        return new ExecutionResult(plan.chainId(), value, Map.copyOf(outputs));
    }

    @FunctionalInterface
    public interface NodeInvoker {
        Object invoke(NodeInvocation invocation);
    }

    public record NodeInvocation(String chainId, OrchestrationGraph.Node node, Object input,
                                 Map<String, Object> priorOutputs) {
        public NodeInvocation {
            priorOutputs = Map.copyOf(priorOutputs == null ? Map.of() : priorOutputs);
        }
    }

    public record ExecutionResult(String chainId, Object output, Map<String, Object> nodeOutputs) {
        public ExecutionResult {
            nodeOutputs = Map.copyOf(nodeOutputs);
        }
    }
}
