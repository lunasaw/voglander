package io.github.lunasaw.voglander.service.vision.runtime;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationValidator;

/** Closed set of editable template nodes. Drafts may contain any non-branching subset of the two chains. */
public record VisionTemplateCanvas(List<Node> nodes, List<Edge> edges) {
    private static final List<String> ORDER = List.of("snap", "asset", "person", "confidence", "publishEvent");
    private static final Map<String, NodeKind> KINDS = Map.of(
        "snap", NodeKind.ZLM_GET_SNAP, "asset", NodeKind.IMAGE_ASSET_STORE, "person", NodeKind.YOLO_PERSON,
        "confidence", NodeKind.PERSON_CONFIDENCE, "publishEvent", NodeKind.EVENT_REPORTER);

    public record Node(String id, String kind, int x, int y, BigDecimal confidenceMin) { }
    public record Edge(String from, String fromPort, String to, String toPort) { }

    public VisionTemplateCanvas {
        if (nodes.size() > 5 || edges.size() > 4) throw invalid();
        var ids = new HashSet<String>();
        for (var node : nodes) {
            var type = KINDS.get(node.id());
            if (type == null || !type.wireName().equals(node.kind()) || !ids.add(node.id())
                || node.x() < 0 || node.x() > 2400 || node.y() < 0 || node.y() > 1600) throw invalid();
            var threshold = node.confidenceMin();
            boolean configurable = type == NodeKind.YOLO_PERSON || type == NodeKind.PERSON_CONFIDENCE;
            if (configurable != (threshold != null) || threshold != null
                && (threshold.signum() < 0 || threshold.compareTo(BigDecimal.ONE) > 0)) throw invalid();
        }
        var incoming = new HashSet<String>();
        var outgoing = new HashSet<String>();
        for (var edge : edges) {
            if (!ids.contains(edge.from()) || !ids.contains(edge.to())
                || !outgoing.add(edge.from()) || !incoming.add(edge.to())) throw invalid();
            boolean bypass = "person".equals(edge.from()) && "publishEvent".equals(edge.to());
            if (!bypass && ORDER.indexOf(edge.to()) != ORDER.indexOf(edge.from()) + 1) throw invalid();
            if (!edge.fromPort().equals(KINDS.get(edge.from()).outputPort())
                || !edge.toPort().equals(KINDS.get(edge.to()).inputPort())) throw invalid();
        }
        nodes = nodes.stream().sorted(Comparator.comparingInt(n -> ORDER.indexOf(n.id()))).toList();
        edges = edges.stream().sorted(Comparator.comparingInt(e -> ORDER.indexOf(e.from()))).toList();
    }

    public boolean complete() {
        // Every edge is forward, every endpoint unique. n-1 edges therefore imply one connected path.
        return edges.size() == nodes.size() - 1 && nodes.stream().filter(n -> !"confidence".equals(n.id())).count() == 4;
    }

    VisionTemplateCanvas withDetector(BigDecimal threshold) {
        return new VisionTemplateCanvas(nodes.stream().map(n -> "person".equals(n.id())
            ? new Node(n.id(), n.kind(), n.x(), n.y(), threshold) : n).toList(), edges);
    }

    String layout() {
        var positions = new JSONObject();
        for (var node : nodes) positions.put(node.id(), JSONObject.of("x", node.x(), "y", node.y()));
        return positions.toJSONString();
    }

    /** Coordinates never enter the immutable graph or execution hashes. */
    String graph(String template, int revision, String name, BigDecimal previousThreshold) {
        var root = JSONObject.of("apiVersion", OrchestrationValidator.API_VERSION, "id", template,
            "revision", revision, "displayName", name, "entryNode", "snap", "exitNodes", JSONArray.of("publishEvent"));
        var steps = new JSONArray();
        for (var node : nodes) {
            var step = JSONObject.of("id", node.id(), "kind", node.kind());
            if (node.confidenceMin() != null) {
                step.put("plugin", JSONObject.of("id", KINDS.get(node.id()).defaultPluginId(),
                    "version", VisionTemplateGraph.PLUGIN_VERSION));
                step.put("config", JSONObject.of("confidenceMin", node.confidenceMin()));
            }
            steps.add(step);
        }
        var links = new JSONArray();
        for (var edge : edges) {
            links.add(JSONObject.of("from", edge.from(), "fromPort", edge.fromPort(), "to", edge.to(), "toPort", edge.toPort()));
        }
        root.put("nodes", steps);
        root.put("edges", links);
        if (nodes.stream().noneMatch(node -> "person".equals(node.id()))) root.put("draftConfidenceMin", previousThreshold);
        return CanonicalJsonHasher.canonicalGraph(root);
    }

    static VisionTemplateCanvas read(String graph, String layout) {
        var root = JSON.parseObject(graph);
        var positions = layout == null ? null : JSON.parseObject(layout);
        var nodes = new ArrayList<Node>();
        var edges = new ArrayList<Edge>();
        var steps = root.getJSONArray("nodes");
        boolean hasFilter = steps.stream().anyMatch(item -> "confidence".equals(((JSONObject) item).get("id")));
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.getJSONObject(i);
            String id = step.getString("id");
            int index = !hasFilter && "publishEvent".equals(id) ? 3 : ORDER.indexOf(id);
            var position = positions == null ? null : positions.getJSONObject(id);
            int x = position == null ? 40 + index * 248 : position.getIntValue("x");
            int y = position == null ? 96 : position.getIntValue("y");
            var config = step.getJSONObject("config");
            var threshold = config == null ? null : config.getBigDecimal("confidenceMin");
            if ("person".equals(id) && config == null) threshold = VisionTemplateGraph.DEFAULT_CONFIDENCE;
            nodes.add(new Node(id, step.getString("kind"), x, y, threshold));
        }
        var links = root.getJSONArray("edges");
        for (int i = 0; i < links.size(); i++) {
            var edge = links.getJSONObject(i);
            edges.add(new Edge(edge.getString("from"), edge.getString("fromPort"),
                edge.getString("to"), edge.getString("toPort")));
        }
        try {
            return new VisionTemplateCanvas(nodes, edges);
        } catch (ServiceException corrupt) {
            throw VisionTemplateService.conflict();
        }
    }

    private static ServiceException invalid() {
        return new ServiceException(ServiceExceptionEnum.PARAM_ERROR);
    }
}
