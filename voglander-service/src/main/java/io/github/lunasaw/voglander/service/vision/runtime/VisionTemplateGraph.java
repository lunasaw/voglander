package io.github.lunasaw.voglander.service.vision.runtime;

import java.math.BigDecimal;
import java.util.Map;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;

/** Keep the original installation byte-compatible. All edits use the actual stored graph. */
final class VisionTemplateGraph {
    static final String OFFICIAL = "builtin-person-presence";
    static final String PLUGIN_VERSION = "1.0.0";
    static final BigDecimal DEFAULT_CONFIDENCE = new BigDecimal("0.65");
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
        BigDecimal threshold = root.getBigDecimal("draftConfidenceMin");
        var nodes = root.getJSONArray("nodes");
        for (int index = 0; index < nodes.size(); index++) {
            var node = nodes.getJSONObject(index);
            if (NodeKind.YOLO_PERSON.wireName().equals(node.get("kind"))) {
                var config = node.getJSONObject("config");
                threshold = config == null ? DEFAULT_CONFIDENCE : config.getBigDecimal("confidenceMin");
                break;
            }
        }
        if (threshold == null || threshold.signum() < 0 || threshold.compareTo(BigDecimal.ONE) > 0) {
            throw VisionTemplateService.conflict();
        }
        return new Settings(root.getString("displayName"), threshold);
    }

    static CompiledExecutionPlan compile(String template, int revision, String graph) {
        var canvas = VisionTemplateCanvas.read(graph, null);
        if (!canvas.complete()) throw VisionTemplateService.conflict();
        var settings = settings(graph);
        var expected = canvas.graph(template, revision, settings.name(), settings.confidenceMin());
        if (!expected.equals(graph)) throw VisionTemplateService.conflict();
        var plan = new OrchestrationCompiler().compile(graph);
        if (!plan.normalizedGraphJson().equals(graph)) throw VisionTemplateService.conflict();
        return plan;
    }

    static Map<String, Object> detectorConfig(CompiledExecutionPlan plan) {
        var node = plan.nodes().stream().filter(item -> item.kind() == NodeKind.YOLO_PERSON)
            .findFirst().orElseThrow(VisionTemplateService::conflict);
        return JSON.parseObject(node.configJson());
    }
}
