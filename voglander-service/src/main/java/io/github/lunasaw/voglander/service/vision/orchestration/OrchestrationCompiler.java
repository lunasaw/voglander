package io.github.lunasaw.voglander.service.vision.orchestration;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/** Turns the platform graph contract into the deterministic serial chain consumed by the runtime adapter. */
public final class OrchestrationCompiler {
    private final OrchestrationValidator validator;

    public OrchestrationCompiler() {
        this(new OrchestrationValidator());
    }

    public OrchestrationCompiler(OrchestrationValidator validator) {
        this.validator = validator;
    }

    public CompiledExecutionPlan compile(String graphJson) {
        OrchestrationGraph graph = validator.validate(graphJson);
        String graphSha = CanonicalJsonHasher.sha256(graph.normalizedJson());
        String chainId = "vision_" + graphSha.substring(0, 24);
        JSONObject plan = new JSONObject();
        plan.put("apiVersion", "voglander.vision.execution-plan.v1");
        plan.put("executionMode", "SERIAL");
        plan.put("chainId", chainId);
        JSONArray nodes = new JSONArray();
        for (OrchestrationGraph.Node node : serialNodes(graph)) {
            JSONObject value = new JSONObject();
            value.put("id", node.id());
            value.put("kind", node.kind().wireName());
            value.put("pluginId", node.plugin().id());
            value.put("version", node.plugin().version());
            if (node.plugin().profile() != null) value.put("profile", node.plugin().profile());
            value.put("config", com.alibaba.fastjson2.JSON.parseObject(node.configJson()));
            nodes.add(value);
        }
        plan.put("nodes", nodes);
        JSONArray edges = new JSONArray();
        for (OrchestrationGraph.Edge edge : graph.edges()) {
            JSONObject value = new JSONObject();
            value.put("from", edge.from());
            value.put("to", edge.to());
            value.put("fromPort", edge.fromPort());
            value.put("toPort", edge.toPort());
            edges.add(value);
        }
        plan.put("edges", edges);
        String planJson = CanonicalJsonHasher.canonicalValue(plan);
        return new CompiledExecutionPlan(chainId, graphSha, CanonicalJsonHasher.sha256(planJson),
            graph.normalizedJson(), planJson, serialNodes(graph), graph.edges());
    }

    private static List<OrchestrationGraph.Node> serialNodes(OrchestrationGraph graph) {
        Map<String, OrchestrationGraph.Node> nodes = new HashMap<>();
        graph.nodes().forEach(node -> nodes.put(node.id(), node));
        Map<String, String> next = new HashMap<>();
        graph.edges().forEach(edge -> next.put(edge.from(), edge.to()));
        List<OrchestrationGraph.Node> ordered = new ArrayList<>();
        String id = graph.entryNode();
        while (id != null) {
            OrchestrationGraph.Node node = nodes.get(id);
            if (node == null) break;
            ordered.add(node);
            id = next.get(id);
        }
        return List.copyOf(ordered);
    }
}
