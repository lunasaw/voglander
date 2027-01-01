package io.github.lunasaw.voglander.service.vision.orchestration;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONReader;

/** Strict designer graph. The trusted catalog, not the browser, defines ports and executable identities. */
public final class PluginFlowCompiler {
    public static final String PYTHON_INSTANCE = "yolo-person-default";
    private static final Pattern ID = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,39}");
    private static final Set<String> NODE_FIELDS = Set.of("id", "kind", "pluginId", "version", "instanceId", "x", "y", "config");
    private static final Set<String> EDGE_FIELDS = Set.of("from", "fromPort", "to", "toPort");
    private static final List<Definition> DEFINITIONS = List.of(
        definition(NodeKind.ZLM_GET_SNAP, false),
        definition(NodeKind.IMAGE_ASSET_STORE, true),
        definition(NodeKind.IMAGE_BRIGHTNESS, false),
        definition(NodeKind.IMAGE_CONTRAST, false),
        definition(NodeKind.METRIC_THRESHOLD, false, new Parameter("threshold", "number", false, 0, 255, 60)),
        definition(NodeKind.METRIC_REPORTER, true),
        definition(NodeKind.YOLO_PERSON, false, new Parameter("confidenceMin", "number", false, 0, 1, 0.65)),
        definition(NodeKind.PERSON_CONFIDENCE, false, new Parameter("confidenceMin", "number", false, 0, 1, 0.85)),
        definition(NodeKind.EVENT_REPORTER, true));

    public record Definition(String kind, String pluginId, String version, String inputPort,
                             String outputPort, boolean terminal, List<Parameter> parameters) { }
    public record Parameter(String name, String type, boolean required, Number min, Number max, Number defaultValue) { }
    public record Problem(String code, String nodeId, String edgeId, String field) { }

    private static Definition definition(NodeKind kind, boolean terminal, Parameter... parameters) {
        return new Definition(kind.wireName(), kind.defaultPluginId(), "1.0.0", kind.inputPort(),
            kind.outputPort(), terminal, List.of(parameters));
    }

    public List<Definition> definitions() { return DEFINITIONS; }

    public CompiledExecutionPlan compile(String graphJson) {
        if (graphJson == null || graphJson.length() > 65536) throw problem("INVALID_GRAPH", null, "graph");
        JSONObject graph;
        try {
            graph = JSON.parseObject(graphJson, JSONReader.Feature.DuplicateKeyValueAsArray);
        } catch (JSONException malformed) {
            throw problem("INVALID_GRAPH", null, "graph");
        }
        if (graph == null || !graph.keySet().equals(Set.of("nodes", "edges"))
            || !(graph.get("nodes") instanceof JSONArray nodes) || nodes.isEmpty() || nodes.size() > 12
            || !(graph.get("edges") instanceof JSONArray edges) || edges.size() > 11) {
            throw problem("INVALID_GRAPH", null, "graph");
        }
        var steps = new LinkedHashMap<String, Step>();
        var kinds = new HashSet<NodeKind>();
        for (Object item : nodes) {
            Step step = step(item);
            var node = step.node();
            if (steps.putIfAbsent(node.id(), step) != null || !kinds.add(node.kind())) {
                throw problem("DUPLICATE_NODE", node.id(), "nodes");
            }
        }
        var links = links(steps, edges);
        return plan(order(steps, links), links);
    }

    private record Step(OrchestrationGraph.Node node, Definition definition, JSONObject raw) { }

    private static Step step(Object value) {
        if (!(value instanceof JSONObject raw) || !raw.keySet().equals(NODE_FIELDS)
            || !(raw.get("id") instanceof String id) || !ID.matcher(id).matches()
            || !coordinate(raw.get("x"), 4096) || !coordinate(raw.get("y"), 2400)
            || !(raw.get("config") instanceof JSONObject config)) {
            throw problem("INVALID_GRAPH", null, "nodes");
        }
        var def = DEFINITIONS.stream().filter(item -> item.kind().equals(raw.get("kind"))).findFirst()
            .orElseThrow(() -> problem("PLUGIN_UNAVAILABLE", id, "kind"));
        var kind = NodeKind.resolve(def.kind()).orElseThrow();
        String instance = kind == NodeKind.YOLO_PERSON ? PYTHON_INSTANCE : def.pluginId();
        if (!def.pluginId().equals(raw.get("pluginId")) || !def.version().equals(raw.get("version"))
            || !instance.equals(raw.get("instanceId"))) {
            throw problem("PLUGIN_UNAVAILABLE", id, "instanceId");
        }
        for (String key : config.keySet()) {
            if (def.parameters().stream().noneMatch(parameter -> parameter.name().equals(key))) {
                throw problem("INVALID_CONFIG", id, "config");
            }
        }
        for (var param : def.parameters()) {
            Object supplied = config.getOrDefault(param.name(), param.defaultValue());
            if (!(supplied instanceof Number number) || !Double.isFinite(number.doubleValue())) {
                throw problem("INVALID_CONFIG", id, param.name());
            }
            BigDecimal decimal = new BigDecimal(number.toString());
            if (decimal.signum() < 0 || decimal.compareTo(BigDecimal.valueOf(param.max().longValue())) > 0) {
                throw problem("INVALID_CONFIG", id, param.name());
            }
            BigDecimal normalized = decimal.stripTrailingZeros();
            config.put(param.name(), normalized.scale() < 0 ? normalized.setScale(0) : normalized);
        }
        var plugin = new OrchestrationGraph.Plugin(def.pluginId(), def.version(), null);
        return new Step(new OrchestrationGraph.Node(id, kind, plugin, CanonicalJsonHasher.canonicalValue(config)), def, raw);
    }

    private static boolean coordinate(Object value, int max) {
        return value instanceof Integer number && number >= 0 && number <= max;
    }

    private static Map<String, OrchestrationGraph.Edge> links(Map<String, Step> steps, JSONArray edges) {
        var links = new HashMap<String, OrchestrationGraph.Edge>();
        var incoming = new HashSet<String>();
        for (Object item : edges) {
            if (!(item instanceof JSONObject raw) || !raw.keySet().equals(EDGE_FIELDS)
                || !(raw.get("from") instanceof String from) || !(raw.get("to") instanceof String to)
                || !(raw.get("fromPort") instanceof String out) || !(raw.get("toPort") instanceof String in)) {
                throw problem("INVALID_GRAPH", null, "edges");
            }
            if (!steps.containsKey(from) || !steps.containsKey(to)) {
                throw problem("DISCONNECTED", steps.containsKey(to) ? to : null, "edges");
            }
            if (from.equals(to)) throw problem("CYCLE", to, "edges");
            if (!out.equals(in) || !out.equals(steps.get(from).definition().outputPort())
                || !in.equals(steps.get(to).definition().inputPort())) {
                throw problem("PORT_MISMATCH", to, "edges");
            }
            if (!incoming.add(to) || links.putIfAbsent(from, new OrchestrationGraph.Edge(from, to, out, in)) != null) {
                throw problem("BRANCH", to, "edges");
            }
        }
        return links;
    }

    private static List<Step> order(Map<String, Step> steps, Map<String, OrchestrationGraph.Edge> links) {
        var current = steps.values().stream().filter(step -> step.definition().inputPort() == null).findFirst()
            .orElseThrow(() -> problem("DISCONNECTED", steps.keySet().iterator().next(), "nodes"));
        var path = new ArrayList<Step>();
        var seen = new HashSet<String>();
        while (true) {
            String id = current.node().id();
            if (!seen.add(id)) throw problem("CYCLE", id, "edges");
            path.add(current);
            var edge = links.get(id);
            if (edge == null) break;
            current = steps.get(edge.to());
        }
        for (String id : steps.keySet()) {
            if (!seen.contains(id)) throw problem("DISCONNECTED", id, "edges");
        }
        if (!current.definition().terminal()) throw problem("INVALID_TERMINAL", current.node().id(), "nodes");
        return path;
    }

    private static CompiledExecutionPlan plan(List<Step> path, Map<String, OrchestrationGraph.Edge> links) {
        var design = new JSONArray();
        var execution = new JSONArray();
        var edges = new ArrayList<OrchestrationGraph.Edge>();
        var ports = new JSONArray();
        for (Step step : path) {
            design.add(step.raw());
            var node = new JSONObject(step.raw());
            node.remove("x");
            node.remove("y");
            execution.add(node);
            var edge = links.get(step.node().id());
            if (edge != null) {
                edges.add(edge);
                ports.add(JSONObject.of("from", edge.from(), "fromPort", edge.fromPort(), "to", edge.to(), "toPort", edge.toPort()));
            }
        }
        String graph = CanonicalJsonHasher.canonicalValue(JSONObject.of("nodes", design, "edges", ports));
        String plan = CanonicalJsonHasher.canonicalValue(JSONObject.of("apiVersion", "voglander.vision.plugin-flow.v1",
            "executionMode", "SERIAL", "nodes", execution, "edges", ports));
        String digest = CanonicalJsonHasher.sha256(plan);
        return new CompiledExecutionPlan("flow_" + digest.substring(0, 24), CanonicalJsonHasher.sha256(graph),
            digest, graph, plan, path.stream().map(Step::node).toList(), edges);
    }

    private static PluginFlowValidationException problem(String code, String node, String field) {
        return new PluginFlowValidationException(new Problem(code, node, null, field));
    }
}
