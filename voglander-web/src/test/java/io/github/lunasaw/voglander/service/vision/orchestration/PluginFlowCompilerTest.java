package io.github.lunasaw.voglander.service.vision.orchestration;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.alibaba.fastjson2.JSONObject;
import static io.github.lunasaw.voglander.service.vision.orchestration.FlowGraphSamples.*;

import static org.junit.jupiter.api.Assertions.*;

class PluginFlowCompilerTest {
    private final PluginFlowCompiler compiler = new PluginFlowCompiler();

    private static JSONObject graph(String name) {
        return detail(name).getJSONObject("graph");
    }

    @Test
    void definitionsMatchInstalledVersionContract() {
        var plugins = data("Catalog", "catalog").getJSONArray("plugins");
        var available = plugins.toJavaList(JSONObject.class).stream().filter(p -> p.getBooleanValue("available")).toList();
        assertEquals(available.size(), compiler.definitions().size());
        for (var item : available) {
            var def = compiler.definitions().stream().filter(d -> d.kind().equals(item.get("kind"))).findFirst().orElseThrow();
            assertEquals(item.get("pluginId"), def.pluginId());
            assertEquals(item.get("version"), def.version());
            assertEquals(item.get("input"), def.inputPort());
            assertEquals(item.get("output"), def.outputPort());
            assertEquals(item.get("terminal"), def.terminal());
            var params = item.getJSONArray("parameters");
            assertEquals(params.size(), def.parameters().size());
            for (var param : def.parameters()) {
                var expected = params.getJSONObject(0);
                assertEquals(expected.get("key"), param.name());
                assertEquals(expected.getDoubleValue("defaultValue"), param.defaultValue().doubleValue());
                assertEquals(expected.getDoubleValue("min"), param.min().doubleValue());
                assertEquals(expected.getDoubleValue("max"), param.max().doubleValue());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Capture", "Metric", "Contrast", "Python"})
    void edgesDetermineOrderAndOnlyLayoutChangesGraphDigest(String scenario) {
        var graph = graph(scenario);
        var original = compiler.compile(graph.toJSONString());
        Collections.reverse(graph.getJSONArray("nodes"));
        Collections.reverse(graph.getJSONArray("edges"));
        assertEquals(original, compiler.compile(graph.toJSONString()));
        graph.getJSONArray("nodes").getJSONObject(0).put("x", 0);
        var moved = compiler.compile(graph.toJSONString());
        assertEquals(data("Valid" + scenario, "validate").getJSONArray("order").toJavaList(String.class),
            moved.nodes().stream().map(OrchestrationGraph.Node::id).toList());
        assertEquals(original.planSha256(), moved.planSha256());
        assertNotEquals(original.graphSha256(), moved.graphSha256());
        assertEquals(moved, compiler.compile(moved.normalizedGraphJson()));
        assertThrows(OrchestrationValidationException.class, () -> new OrchestrationCompiler().compile(graph.toJSONString()));
    }

    @Test
    void reportsFrozenIssueCodesOnTheAffectedNode() {
        reject("Metric", g -> g.getJSONArray("edges").getJSONObject(3).put("toPort", "image"), "Edge");
        reject("Python", g -> g.getJSONArray("nodes").getJSONObject(2).put("instanceId", "uninstalled"), "Binding");
        reject("Capture", g -> g.getJSONArray("edges").clear(), "Graph");
        reject("Metric", g -> g.getJSONArray("nodes").getJSONObject(3).getJSONObject("config").put("threshold", 256), "Param");
    }

    private void reject(String scenario, Consumer<JSONObject> change, String issue) {
        var graph = graph(scenario);
        change.accept(graph);
        var expected = data("Invalid" + issue, "validate").getJSONArray("issues").getJSONObject(0);
        var problem = assertThrows(PluginFlowValidationException.class,
            () -> compiler.compile(graph.toJSONString())).problems().get(0);
        assertEquals(expected.get("code"), problem.code());
        assertEquals(expected.get("nodeId"), problem.nodeId());
    }

    @Test
    void rejectsUntrustedFieldsInvalidTypesDuplicatePluginsBranchAndCycles() {
        List<Consumer<JSONObject>> mutations = List.of(
            g -> g.put("expression", "forbidden"),
            g -> g.getJSONArray("nodes").getJSONObject(2).put("path", "/invalid"),
            g -> g.getJSONArray("nodes").getJSONObject(2).put("version", "2.0.0"),
            g -> g.getJSONArray("nodes").getJSONObject(2).put("x", 1.5),
            g -> g.getJSONArray("nodes").getJSONObject(2).put("x", 4097),
            g -> g.getJSONArray("nodes").getJSONObject(3).getJSONObject("config").put("threshold", "60"),
            g -> g.getJSONArray("nodes").getJSONObject(2).getJSONObject("config").put("script", "forbidden"),
            g -> g.getJSONArray("nodes").getJSONObject(2).put("id", "store"),
            g -> g.getJSONArray("nodes").add(g.getJSONArray("nodes").get(2)),
            g -> g.getJSONArray("edges").add(g.getJSONArray("edges").get(1)),
            g -> g.getJSONArray("edges").getJSONObject(3).put("to", "threshold"),
            g -> g.getJSONArray("edges").getJSONObject(3).put("from", "brightness"),
            g -> g.getJSONArray("nodes").remove(4));
        for (var mutate : mutations) {
            var graph = graph("Metric");
            mutate.accept(graph);
            assertThrows(PluginFlowValidationException.class, () -> compiler.compile(graph.toJSONString()));
        }
    }

    @Test
    void reusedLiteFlowChainReadsCurrentNodeAndConfiguration() {
        var invokers = new EnumMap<NodeKind, LiteFlowGraphExecutionEngine.NodeInvoker>(NodeKind.class);
        for (var kind : NodeKind.values()) {
            invokers.put(kind, invocation -> invocation.node().id() + invocation.node().configJson());
        }
        var graph = graph("Metric");
        var first = compiler.compile(graph.toJSONString());
        var threshold = graph.getJSONArray("nodes").getJSONObject(3);
        threshold.getJSONObject("config").clear();
        threshold.put("id", "newId");
        graph.getJSONArray("edges").getJSONObject(2).put("to", "newId");
        graph.getJSONArray("edges").getJSONObject(3).put("from", "newId");
        var second = compiler.compile(graph.toJSONString());
        try (var engine = new LiteFlowGraphExecutionEngine(invokers)) {
            assertTrue(engine.execute(first, "input").nodeOutputs().get("threshold").toString().contains("75"));
            var output = engine.execute(second, "input").nodeOutputs();
            assertFalse(output.containsKey("threshold"));
            assertTrue(output.get("newId").toString().contains("60"));
        }
    }
}
