package io.github.lunasaw.voglander.service.vision.orchestration;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Parsed, immutable view of a graph submitted to the control plane. */
public record OrchestrationGraph(
    String apiVersion,
    String id,
    int revision,
    String displayName,
    String entryNode,
    List<String> exitNodes,
    List<Node> nodes,
    List<Edge> edges,
    String normalizedJson
) {
    public OrchestrationGraph {
        nodes = List.copyOf(nodes == null ? List.of() : nodes);
        edges = List.copyOf(edges == null ? List.of() : edges);
        exitNodes = List.copyOf(exitNodes == null ? List.of() : exitNodes);
    }

    public record Plugin(String id, String version, String profile) { }

    public record Node(String id, NodeKind kind, Plugin plugin, String configJson) {
        public Node {
            if (plugin == null) plugin = new Plugin(kind == null ? null : kind.defaultPluginId(), "1.0.0", null);
            if (configJson == null) configJson = "{}";
        }
    }

    public record Edge(String from, String to, String fromPort, String toPort) { }

    static OrchestrationGraph parse(JSONObject root, String normalized) {
        String apiVersion = root.getString("apiVersion");
        String id = root.getString("id");
        int revision = root.getIntValue("revision", 0);
        String displayName = root.getString("displayName");
        String entry = root.getString("entryNode");
        List<String> exits = new ArrayList<>();
        JSONArray exitArray = root.getJSONArray("exitNodes");
        if (exitArray != null) for (Object item : exitArray) exits.add(String.valueOf(item));
        List<Node> nodes = new ArrayList<>();
        JSONArray nodeArray = root.getJSONArray("nodes");
        if (nodeArray != null) for (Object item : nodeArray) {
            JSONObject raw = (JSONObject) item;
            String nodeId = raw.getString("id");
            String kindValue = raw.getString("kind");
            JSONObject plugin = raw.getJSONObject("plugin");
            String pluginId = plugin == null ? null : plugin.getString("id");
            String version = plugin == null ? null : plugin.getString("version");
            String profile = plugin == null ? null : plugin.getString("profile");
            NodeKind kind = NodeKind.resolveLegacy(kindValue).orElse(null);
            if (kind == null) kind = NodeKind.resolveLegacy(pluginId).orElse(null);
            if (pluginId == null && kind != null) pluginId = kind.defaultPluginId();
            if (version == null && kind != null) version = "1.0.0";
            JSONObject config = raw.getJSONObject("config");
            nodes.add(new Node(nodeId, kind, new Plugin(pluginId, version, profile),
                config == null ? "{}" : CanonicalJsonHasher.canonicalValue(config)));
        }
        List<Edge> edges = new ArrayList<>();
        JSONArray edgeArray = root.getJSONArray("edges");
        if (edgeArray != null) for (Object item : edgeArray) {
            JSONObject edge = (JSONObject) item;
            edges.add(new Edge(edge.getString("from"), edge.getString("to"), edge.getString("fromPort"),
                edge.getString("toPort")));
        }
        return new OrchestrationGraph(apiVersion, id, revision, displayName, entry, exits, nodes, edges, normalized);
    }
}
