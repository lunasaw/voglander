package io.github.lunasaw.voglander.service.vision.orchestration;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Validates the deliberately narrow serial graph supported by the first runtime. */
public final class OrchestrationValidator {
    public static final String API_VERSION = "voglander.vision.orchestration.v1";

    public OrchestrationGraph validate(String graphJson) {
        JSONObject root;
        try {
            root = JSON.parseObject(graphJson);
        } catch (RuntimeException malformed) {
            throw invalid("graph JSON is malformed");
        }
        if (root == null) throw invalid("graph JSON must be an object");
        try {
            CanonicalJsonHasher.sortGraphCollections(root);
            for (String inputKey : List.of("inputs", "mediaInputs", "inputPorts")) {
                JSONArray inputs = root.getJSONArray(inputKey);
                if (inputs != null && inputs.size() > 1) {
                    throw new OrchestrationValidationException(
                        OrchestrationErrorCode.ORCHESTRATION_MULTIMEDIA_INPUT_UNSUPPORTED,
                        "the serial POC accepts one media input");
                }
            }
            String normalized = CanonicalJsonHasher.canonicalValue(root);
            OrchestrationGraph graph = OrchestrationGraph.parse(root, normalized);
            validateHeader(graph);
            validateNodes(graph);
            validateEdges(graph);
            validateSerialTopology(graph);
            return graph;
        } catch (OrchestrationValidationException known) {
            throw known;
        } catch (RuntimeException malformed) {
            throw invalid("graph JSON has an invalid shape");
        }
    }

    private void validateHeader(OrchestrationGraph graph) {
        if (!API_VERSION.equals(graph.apiVersion()) || !validId(graph.id()) || graph.revision() < 1
            || graph.nodes().isEmpty() || graph.entryNode() == null || graph.exitNodes().size() != 1) {
            throw invalid("missing or invalid graph header");
        }
    }

    private void validateNodes(OrchestrationGraph graph) {
        Set<String> ids = new HashSet<>();
        Set<NodeKind> kinds = new HashSet<>();
        for (OrchestrationGraph.Node node : graph.nodes()) {
            if (!validId(node.id()) || !ids.add(node.id())) throw invalid("duplicate or invalid node id");
            if (node.kind() == null) {
                throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_NODE_KIND_UNSUPPORTED,
                    "node kind is not supported");
            }
            if (!kinds.add(node.kind())) {
                throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_COMPLEX_GRAPH_UNSUPPORTED,
                    "a node kind may occur only once in the serial POC");
            }
            if (node.kind() == NodeKind.PERSON_CONFIDENCE) {
                var config = JSON.parseObject(node.configJson());
                if (!node.kind().defaultPluginId().equals(node.plugin().id()) || !"1.0.0".equals(node.plugin().version())
                    || node.plugin().profile() != null || config.size() != 1
                    || !(config.get("confidenceMin") instanceof Number)
                    || config.getBigDecimal("confidenceMin").signum() < 0
                    || config.getBigDecimal("confidenceMin").compareTo(BigDecimal.ONE) > 0) {
                    throw invalid("invalid confidence filter");
                }
            }
            if (node.plugin().id() == null || node.plugin().id().isBlank()) {
                throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_NODE_KIND_UNSUPPORTED,
                    "node plugin is required");
            }
            if (node.plugin().version() != null && !node.plugin().version().matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9.-]+)?")) {
                throw invalid("node plugin version is invalid");
            }
        }
        kinds.remove(NodeKind.PERSON_CONFIDENCE);
        if (!kinds.equals(Set.of(NodeKind.ZLM_GET_SNAP, NodeKind.IMAGE_ASSET_STORE,
            NodeKind.YOLO_PERSON, NodeKind.EVENT_REPORTER))) {
            throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_COMPLEX_GRAPH_UNSUPPORTED,
                "the four required nodes and at most one confidence filter are supported");
        }
    }

    private void validateEdges(OrchestrationGraph graph) {
        Map<String, OrchestrationGraph.Node> nodes = new HashMap<>();
        graph.nodes().forEach(node -> nodes.put(node.id(), node));
        if (graph.edges().size() != graph.nodes().size() - 1) {
            throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_COMPLEX_GRAPH_UNSUPPORTED,
                "only a single serial chain is supported");
        }
        Set<String> edgeKeys = new HashSet<>();
        for (OrchestrationGraph.Edge edge : graph.edges()) {
            OrchestrationGraph.Node from = nodes.get(edge.from());
            OrchestrationGraph.Node to = nodes.get(edge.to());
            if (from == null || to == null || from == to || !edgeKeys.add(edge.from() + "\u0000" + edge.to())) {
                throw invalid("edge references an unknown or duplicate node");
            }
            if (edge.fromPort() == null || edge.toPort() == null || !edge.fromPort().equals(edge.toPort())
                || !edge.fromPort().equals(from.kind().outputPort()) || !edge.toPort().equals(to.kind().inputPort())) {
                throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_PORT_INVALID,
                    "edge ports are incompatible");
            }
        }
    }

    private void validateSerialTopology(OrchestrationGraph graph) {
        Map<String, Integer> incoming = new LinkedHashMap<>();
        Map<String, Integer> outgoing = new LinkedHashMap<>();
        Map<String, List<String>> adjacency = new HashMap<>();
        graph.nodes().forEach(node -> {
            incoming.put(node.id(), 0);
            outgoing.put(node.id(), 0);
            adjacency.put(node.id(), new java.util.ArrayList<>());
        });
        for (OrchestrationGraph.Edge edge : graph.edges()) {
            incoming.compute(edge.to(), (ignored, count) -> count + 1);
            outgoing.compute(edge.from(), (ignored, count) -> count + 1);
            adjacency.get(edge.from()).add(edge.to());
        }
        List<String> entries = incoming.entrySet().stream().filter(item -> item.getValue() == 0).map(Map.Entry::getKey).toList();
        List<String> exits = outgoing.entrySet().stream().filter(item -> item.getValue() == 0).map(Map.Entry::getKey).toList();
        if (entries.size() != 1 || exits.size() != 1 || !graph.entryNode().equals(entries.get(0))
            || graph.exitNodes().size() != 1 || !graph.exitNodes().contains(exits.get(0))) {
            throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_ENTRY_EXIT_INVALID,
                "graph must have one declared entry and one declared exit");
        }
        for (var count : incoming.values()) if (count > 1) throw complex("parallel input is unsupported");
        for (var count : outgoing.values()) if (count > 1) throw complex("parallel output is unsupported");
        Set<String> visited = new HashSet<>();
        Set<String> visiting = new HashSet<>();
        // Report a cycle deterministically before the more general disconnected/entry diagnostics.
        for (String node : adjacency.keySet()) {
            if (!visited.contains(node)) detectCycle(node, adjacency, visiting, visited);
        }
        if (visited.size() != graph.nodes().size()) throw complex("graph is disconnected");
    }

    private void detectCycle(String node, Map<String, List<String>> adjacency, Set<String> visiting, Set<String> visited) {
        if (visited.contains(node)) return;
        if (!visiting.add(node)) {
            throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_CYCLE_UNSUPPORTED,
                "cycles are not supported by the POC");
        }
        for (String next : adjacency.getOrDefault(node, List.of())) detectCycle(next, adjacency, visiting, visited);
        visiting.remove(node);
        visited.add(node);
    }

    private static boolean validId(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,95}");
    }

    private static OrchestrationValidationException invalid(String message) {
        return new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_GRAPH_INVALID, message);
    }

    private static OrchestrationValidationException complex(String message) {
        return new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_COMPLEX_GRAPH_UNSUPPORTED, message);
    }
}
