package io.github.lunasaw.voglander.service.vision.orchestration;

import java.util.List;

/** Immutable serial execution plan persisted with an orchestration release. */
public record CompiledExecutionPlan(
    String chainId,
    String graphSha256,
    String planSha256,
    String normalizedGraphJson,
    String planJson,
    List<OrchestrationGraph.Node> nodes,
    List<OrchestrationGraph.Edge> edges
) {
    public CompiledExecutionPlan {
        nodes = List.copyOf(nodes);
        edges = List.copyOf(edges);
    }
}
