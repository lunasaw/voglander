package io.github.lunasaw.voglander.service.vision.orchestration;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Canonical JSON and SHA-256 utilities used for immutable orchestration releases. */
public final class CanonicalJsonHasher {
    private CanonicalJsonHasher() { }

    public static String canonicalize(String json) {
        if (json == null || json.isBlank()) {
            throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_GRAPH_INVALID,
                "graph JSON is required");
        }
        try {
            return canonicalValue(JSON.parse(json));
        } catch (RuntimeException failure) {
            if (failure instanceof OrchestrationValidationException) throw failure;
            throw new OrchestrationValidationException(OrchestrationErrorCode.ORCHESTRATION_GRAPH_INVALID,
                "graph JSON is malformed");
        }
    }

    public static String sha256(String canonicalJson) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(canonicalJson.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static String canonicalHash(String json) {
        return sha256(canonicalize(json));
    }

    @SuppressWarnings("unchecked")
    static String canonicalValue(Object value) {
        if (value == null) return "null";
        if (value instanceof JSONObject object) {
            Map<String, Object> sorted = new TreeMap<>();
            object.forEach((key, item) -> sorted.put(key, item));
            return canonicalMap(sorted);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), item));
            return canonicalMap(sorted);
        }
        if (value instanceof JSONArray array) {
            return canonicalList(array);
        }
        if (value instanceof List<?> list) {
            return canonicalList(list);
        }
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return JSON.toJSONString(value);
        }
        return JSON.toJSONString(value);
    }

    private static String canonicalMap(Map<String, Object> map) {
        StringBuilder output = new StringBuilder("{");
        boolean first = true;
        for (var entry : map.entrySet()) {
            if (!first) output.append(',');
            first = false;
            output.append(JSON.toJSONString(entry.getKey())).append(':').append(canonicalValue(entry.getValue()));
        }
        return output.append('}').toString();
    }

    private static String canonicalList(Iterable<?> list) {
        StringBuilder output = new StringBuilder("[");
        boolean first = true;
        for (Object item : list) {
            if (!first) output.append(',');
            first = false;
            output.append(canonicalValue(item));
        }
        return output.append(']').toString();
    }

    /** Normalize a freshly assembled graph without requiring an incomplete draft to be executable. */
    public static String canonicalGraph(JSONObject graph) {
        sortGraphCollections(graph);
        return canonicalValue(graph);
    }

    /** Sort only graph collections whose order has no semantic meaning. */
    static void sortGraphCollections(JSONObject graph) {
        JSONArray nodes = graph.getJSONArray("nodes");
        if (nodes != null) {
            List<Object> values = new ArrayList<>(nodes);
            values.sort(Comparator.comparing(value -> String.valueOf(((JSONObject) value).getString("id"))));
            graph.put("nodes", new JSONArray(values));
        }
        JSONArray edges = graph.getJSONArray("edges");
        if (edges != null) {
            List<Object> values = new ArrayList<>(edges);
            values.sort(Comparator.comparing(CanonicalJsonHasher::edgeSortKey));
            graph.put("edges", new JSONArray(values));
        }
    }

    private static String edgeSortKey(Object value) {
        JSONObject edge = (JSONObject) value;
        return String.join("\u0000", edge.getString("from"), edge.getString("to"),
            edge.getString("fromPort"), edge.getString("toPort"));
    }
}
