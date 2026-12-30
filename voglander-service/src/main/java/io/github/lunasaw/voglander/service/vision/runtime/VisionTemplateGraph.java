package io.github.lunasaw.voglander.service.vision.runtime;

import java.math.BigDecimal;
import java.util.Map;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;

/** Only the display name and the person detector threshold are editable. Keep the P0 graph byte-compatible. */
final class VisionTemplateGraph {
    static final String OFFICIAL = "builtin-person-presence";
    static final String PLUGIN_VERSION = "1.0.0";
    private static final BigDecimal DEFAULT_CONFIDENCE = new BigDecimal("0.65");
    static final String BUILTIN = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"builtin-person-presence","revision":1,
         "displayName":"人员出现检测","entryNode":"snap","exitNodes":["publishEvent"],
         "nodes":[{"id":"snap","kind":"zlm.getSnap"},{"id":"asset","kind":"image.asset.store"},
                  {"id":"person","kind":"yolo.person"},{"id":"publishEvent","kind":"event.reporter"}],
         "edges":[{"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
                  {"from":"asset","to":"person","fromPort":"image","toPort":"image"},
                  {"from":"person","to":"publishEvent","fromPort":"result","toPort":"result"}]}
        """;

    private VisionTemplateGraph() { }

    record Settings(String name, BigDecimal confidenceMin) { }

    static Settings settings(String graph) {
        var root = JSON.parseObject(graph);
        var config = person(root).getJSONObject("config");
        BigDecimal threshold = config == null ? DEFAULT_CONFIDENCE : config.getBigDecimal("confidenceMin");
        if (threshold == null || threshold.signum() < 0 || threshold.compareTo(BigDecimal.ONE) > 0) {
            throw VisionTemplateService.conflict();
        }
        return new Settings(root.getString("displayName"), threshold);
    }

    static CompiledExecutionPlan compile(String templateId, int revision, Settings settings) {
        var root = JSON.parseObject(BUILTIN);
        root.put("id", templateId);
        root.put("revision", revision);
        root.put("displayName", settings.name());
        var detector = person(root);
        detector.put("plugin", JSONObject.of("id", NodeKind.YOLO_PERSON.defaultPluginId(), "version", PLUGIN_VERSION));
        detector.put("config", JSONObject.of("confidenceMin", settings.confidenceMin()));
        return new OrchestrationCompiler().compile(root.toJSONString());
    }

    static Map<String, Object> detectorConfig(CompiledExecutionPlan plan) {
        var node = plan.nodes().stream().filter(item -> item.kind() == NodeKind.YOLO_PERSON)
            .findFirst().orElseThrow(VisionTemplateService::conflict);
        return JSON.parseObject(node.configJson());
    }

    private static JSONObject person(JSONObject root) {
        for (Object node : root.getJSONArray("nodes")) {
            if (node instanceof JSONObject value && NodeKind.YOLO_PERSON.wireName().equals(value.get("kind"))) return value;
        }
        throw VisionTemplateService.conflict();
    }
}
