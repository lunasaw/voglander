package io.github.lunasaw.voglander.service.vision.orchestration;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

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
    // A template only knows the step indexes. Every invocation owns its own immutable plan.
    private final Map<Integer, RegisteredChain> chains = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private boolean closed;

    public LiteFlowGraphExecutionEngine(Map<NodeKind, NodeInvoker> invokers) {
        if (invokers != null) this.invokers.putAll(invokers);
        LiteflowConfig config = new LiteflowConfig();
        config.setRuleSource("");
        this.flowExecutor = new FlowExecutor(config);
    }

    public ExecutionResult execute(CompiledExecutionPlan plan, Object initialInput) {
        Objects.requireNonNull(plan, "plan");
        int count = plan.nodes().size();
        if (count < 1 || count > 12) throw new IllegalArgumentException("Invalid serial plan length");
        for (var node : plan.nodes()) {
            if (!invokers.containsKey(node.kind())) throw new IllegalStateException("No executor for " + node.kind().wireName());
        }
        lifecycle.readLock().lock();
        try {
            if (closed) throw new IllegalStateException("Vision engine is closed");
            RegisteredChain chain = chains.computeIfAbsent(count, this::register);
            ExecutionContext context = new ExecutionContext(plan, initialInput);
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
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    private RegisteredChain register(int count) {
        // FlowBus is shared by all engine instances. Keep opaque graph IDs out of the EL grammar.
        String internal = "vision_chain_" + SEQUENCE.incrementAndGet();
        var nodeIds = new java.util.ArrayList<String>();
        try {
            for (int index = 0; index < count; index++) {
                String id = internal + "_node_" + index;
                FlowBus.addManagedNode(id, new DelegatingNode(index));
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
        lifecycle.writeLock().lock();
        try {
            closed = true;
            chains.values().forEach(chain -> {
                FlowBus.removeChain(chain.internalChainId());
                chain.nodeIds().forEach(FlowBus::removeNode);
            });
            chains.clear();
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    private final class DelegatingNode extends NodeComponent {
        private final int index;

        private DelegatingNode(int index) {
            this.index = index;
            setType(NodeTypeEnum.COMMON);
        }

        @Override
        public void process() {
            ExecutionContext context = getRequestData();
            var node = context.plan.nodes().get(index);
            var invocation = new NodeInvocation(context.plan.chainId(), node, context.current, context.outputs);
            Object value = invokers.get(node.kind()).invoke(invocation);
            context.current = value;
            context.outputs.put(node.id(), value);
        }
    }

    private static final class ExecutionContext {
        private final CompiledExecutionPlan plan;
        private Object current;
        private final Map<String, Object> outputs = new java.util.LinkedHashMap<>();

        private ExecutionContext(CompiledExecutionPlan plan, Object initialInput) {
            this.plan = plan;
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
