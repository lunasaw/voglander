package io.github.lunasaw.voglander.service.vision.orchestration;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import com.yomahub.liteflow.builder.el.LiteFlowChainELBuilder;
import com.yomahub.liteflow.core.FlowExecutor;
import com.yomahub.liteflow.core.NodeComponent;
import com.yomahub.liteflow.enums.NodeTypeEnum;
import com.yomahub.liteflow.flow.FlowBus;
import com.yomahub.liteflow.property.LiteflowConfig;

/**
 * LiteFlow boundary for the POC. The graph contract stays independent of the engine API, so a real LiteFlow
 * starter can replace this adapter without changing plugin manifests or task facts. The initial adapter intentionally
 * exposes only a serial dynamic chain.
 */
public final class LiteFlowGraphExecutionEngine implements AutoCloseable {
    private static final java.util.concurrent.atomic.AtomicLong SEQUENCE = new java.util.concurrent.atomic.AtomicLong();
    private final Map<NodeKind, NodeInvoker> invokers = new EnumMap<>(NodeKind.class);
    private final FlowExecutor flowExecutor;
    private final Map<String, RegisteredChain> chains = new ConcurrentHashMap<>();

    public LiteFlowGraphExecutionEngine(Map<NodeKind, NodeInvoker> invokers) {
        if (invokers != null) this.invokers.putAll(invokers);
        LiteflowConfig config = new LiteflowConfig();
        config.setRuleSource("");
        this.flowExecutor = new FlowExecutor(config);
    }

    public ExecutionResult execute(CompiledExecutionPlan plan, Object initialInput) {
        Objects.requireNonNull(plan, "plan");
        RegisteredChain chain = chains.computeIfAbsent(plan.chainId(), ignored -> register(plan));
        ExecutionContext context = new ExecutionContext(initialInput);
        try {
            var response = flowExecutor.execute2Resp(chain.internalChainId(), context);
            if (!response.isSuccess()) {
                if (response.getCause() instanceof RuntimeException failure) throw failure;
                throw new IllegalStateException("LiteFlow chain failed", response.getCause());
            }
            return new ExecutionResult(plan.chainId(), context.current, Map.copyOf(context.outputs));
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("LiteFlow chain execution failed", failure);
        }
    }

    private RegisteredChain register(CompiledExecutionPlan plan) {
        // FlowBus is shared by all engine instances. Keep opaque graph IDs out of the EL grammar.
        String internal = "vision_chain_" + SEQUENCE.incrementAndGet();
        var nodeIds = new java.util.ArrayList<String>();
        try {
            for (var node : plan.nodes()) {
                NodeInvoker invoker = invokers.get(node.kind());
                if (invoker == null) throw new IllegalStateException("No executor for " + node.kind().wireName());
                String id = internal + "_node_" + nodeIds.size();
                FlowBus.addManagedNode(id, new DelegatingNode(plan.chainId(), node, invoker));
                nodeIds.add(id);
            }
            LiteFlowChainELBuilder.createChain().setChainId(internal).setChainName(internal)
                .setEL("THEN(" + String.join(",", nodeIds) + ")").build();
            return new RegisteredChain(internal, java.util.List.copyOf(nodeIds));
        } catch (RuntimeException failure) {
            FlowBus.removeChain(internal);
            nodeIds.forEach(FlowBus::removeNode);
            throw failure;
        }
    }

    @Override
    public void close() {
        chains.values().forEach(chain -> {
            FlowBus.removeChain(chain.internalChainId());
            chain.nodeIds().forEach(FlowBus::removeNode);
        });
        chains.clear();
    }

    private static final class DelegatingNode extends NodeComponent {
        private final String chainId;
        private final OrchestrationGraph.Node node;
        private final NodeInvoker invoker;

        private DelegatingNode(String chainId, OrchestrationGraph.Node node, NodeInvoker invoker) {
            this.chainId = chainId;
            this.node = node;
            this.invoker = invoker;
            setType(NodeTypeEnum.COMMON);
        }

        @Override
        public void process() {
            ExecutionContext context = getRequestData();
            Object value = invoker.invoke(new NodeInvocation(chainId, node, context.current,
                Map.copyOf(context.outputs)));
            context.current = value;
            context.outputs.put(node.id(), value);
        }
    }

    private static final class ExecutionContext {
        private Object current;
        private final Map<String, Object> outputs = new java.util.LinkedHashMap<>();

        private ExecutionContext(Object initialInput) {
            current = initialInput;
        }
    }

    private record RegisteredChain(String internalChainId, java.util.List<String> nodeIds) { }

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
