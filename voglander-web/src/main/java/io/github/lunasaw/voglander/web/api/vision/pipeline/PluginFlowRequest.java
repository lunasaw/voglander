package io.github.lunasaw.voglander.web.api.vision.pipeline;

import static io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateHttp.invalid;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowTasks;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService.FlowRequest;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.Set;

/** Decode the exact Apifox request shape before handing a closed graph to the compiler. */
final class PluginFlowRequest {
    private static final Set<String> PORTS = Set.of("frame", "image", "metric", "result");
    private PluginFlowRequest() {}
    record Draft(String taskName, @Size(min = 1, max = 128) String deviceId,
                 @Size(min = 1, max = 128) String channelId, @Min(5) @Max(3600) int intervalSeconds, String graph) {
        FlowRequest request() { return new FlowRequest(taskName, deviceId, channelId, intervalSeconds, graph); }
    }
    record Control(PluginFlowTasks.Action action, int expectedVersion) {}
    record Command(String requestId, VisionPluginOperations.Action action, String expectedRevision, String retryOf) {}

    static JSONObject fields(Object value, String... keys) {
        if (!(value instanceof JSONObject object) || !object.keySet().equals(Set.of(keys))) throw invalid();
        return object;
    }

    static String text(JSONObject object, String key) {
        if (!(object.get(key) instanceof String value) || value.isEmpty()) throw invalid();
        return value;
    }

    static String id(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.-]{1,128}")) throw invalid();
        return value;
    }

    static String requestId(JSONObject value) {
        String key = text(value, "requestId");
        if (!key.matches("[A-Za-z0-9_-]{16,96}")) throw invalid();
        return key;
    }

    static Draft draft(Object input) {
        var task = fields(input, "taskName", "deviceId", "channelId", "intervalSeconds", "graph");
        if (!(task.get("intervalSeconds") instanceof Integer interval)) throw invalid();
        var graph = fields(task.get("graph"), "nodes", "edges");
        if (!(graph.get("nodes") instanceof JSONArray nodes) || nodes.isEmpty() || nodes.size() > 12
            || !(graph.get("edges") instanceof JSONArray edges) || edges.size() > 11) throw invalid();
        for (var raw : nodes) {
            var node = fields(raw, "id", "kind", "pluginId", "version", "instanceId", "x", "y", "config");
            for (var field : Set.of("pluginId", "instanceId", "kind")) id(text(node, field));
            if (!text(node, "id").matches("[A-Za-z][A-Za-z0-9_-]{0,39}") || text(node, "version").length() > 48
                || !(node.get("x") instanceof Integer x) || x < 0 || x > 4096
                || !(node.get("y") instanceof Integer y) || y < 0 || y > 2400
                || !(node.get("config") instanceof JSONObject config)
                || !Set.of("threshold", "confidenceMin").containsAll(config.keySet())
                || config.values().stream().anyMatch(v -> !(v instanceof Number))) throw invalid();
        }
        for (var raw : edges) {
            var edge = fields(raw, "from", "to", "fromPort", "toPort");
            for (var field : Set.of("from", "to")) {
                if (!text(edge, field).matches("[A-Za-z][A-Za-z0-9_-]{0,39}")) throw invalid();
                if (!PORTS.contains(text(edge, field + "Port"))) throw invalid();
            }
        }
        return new Draft(VisionDraftRequest.templateName(text(task, "taskName")), text(task, "deviceId"),
            text(task, "channelId"), interval, graph.toJSONString());
    }

    static Control control(JSONObject input) {
        fields(input, "action", "expectedVersion");
        if (!(input.get("expectedVersion") instanceof Integer version) || version < 0) throw invalid();
        try {
            return new Control(PluginFlowTasks.Action.valueOf(text(input, "action")), version);
        } catch (IllegalArgumentException unknownAction) {
            throw invalid();
        }
    }

    static Command command(JSONObject input) {
        if (!Boolean.TRUE.equals(input.get("confirmed"))) throw invalid();
        boolean retry = "RETRY".equals(text(input, "action"));
        if (retry) fields(input, "requestId", "action", "expectedRevision", "confirmed", "retryOf");
        else fields(input, "requestId", "action", "expectedRevision", "confirmed");
        try {
            return new Command(requestId(input), VisionPluginOperations.Action.valueOf(text(input, "action")),
                id(text(input, "expectedRevision")), retry ? id(text(input, "retryOf")) : null);
        } catch (IllegalArgumentException unknownAction) {
            throw invalid();
        }
    }

    static void query(HttpServletRequest request, String... keys) {
        if (!Set.of(keys).containsAll(request.getParameterMap().keySet())) throw invalid();
        for (String[] values : request.getParameterMap().values()) {
            if (values.length != 1 || values[0].isEmpty()) throw invalid();
        }
    }
}
