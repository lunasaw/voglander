package io.github.lunasaw.voglander.service.vision.orchestration;

import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OrchestrationCompilerTest {
    private static final String GRAPH = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"presence","revision":1,
         "displayName":"Presence","entryNode":"snap","exitNodes":["report"],
         "nodes":[
           {"id":"report","kind":"event.reporter"},
           {"id":"person","kind":"yolo.person","plugin":{"id":"lunasaw.yolo-person","version":"1.0.0","profile":"py311-cpu"}},
           {"id":"snap","kind":"zlm.getSnap"},
           {"id":"asset","kind":"image.asset.store"}],
         "edges":[
           {"from":"person","to":"report","fromPort":"result","toPort":"result"},
           {"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
           {"from":"asset","to":"person","fromPort":"image","toPort":"image"}]}
        """;

    @Test
    void normalizesGraphAndExecutesDynamicSerialChain() {
        OrchestrationCompiler compiler = new OrchestrationCompiler();
        CompiledExecutionPlan plan = compiler.compile(GRAPH);
        assertEquals(64, plan.graphSha256().length());
        assertEquals(64, plan.planSha256().length());
        assertEquals("vision_" + plan.graphSha256().substring(0, 24), plan.chainId());

        Map<NodeKind, LiteFlowGraphExecutionEngine.NodeInvoker> invokers = new EnumMap<>(NodeKind.class);
        StringBuilder order = new StringBuilder();
        for (NodeKind kind : NodeKind.values()) {
            invokers.put(kind, invocation -> {
                order.append(invocation.node().kind().wireName()).append('|');
                return invocation.node().id();
            });
        }
        try (var engine = new LiteFlowGraphExecutionEngine(invokers)) {
            var result = engine.execute(plan, "input");
            assertEquals("zlm.getSnap|image.asset.store|yolo.person|event.reporter|", order.toString());
            assertEquals("report", result.output());
        }
    }

    @Test
    void opaqueGraphIdentifiersStayOutOfTheExpressionLanguageAndEngineInstancesAreIsolated() {
        var plan = new OrchestrationCompiler().compile(GRAPH.replace("\"snap\"", "\"front-door.v2\"")
            .replace("\"report\"", "\"event-final.v1\""));
        Map<NodeKind, LiteFlowGraphExecutionEngine.NodeInvoker> first = new EnumMap<>(NodeKind.class);
        Map<NodeKind, LiteFlowGraphExecutionEngine.NodeInvoker> second = new EnumMap<>(NodeKind.class);
        for (NodeKind kind : NodeKind.values()) {
            first.put(kind, invocation -> "first:" + invocation.node().id());
            second.put(kind, invocation -> "second:" + invocation.node().id());
        }
        try (var other = new LiteFlowGraphExecutionEngine(second)) {
            try (var engine = new LiteFlowGraphExecutionEngine(first)) {
                var result = engine.execute(plan, "input");
                assertEquals("first:front-door.v2", result.nodeOutputs().get("front-door.v2"));
                assertEquals("first:event-final.v1", result.output());
                assertEquals("second:event-final.v1", other.execute(plan, "input").output());
            }
            assertEquals("second:event-final.v1", other.execute(plan, "input").output());
        }
    }

    @Test
    void hashesAreStableWhenObjectAndCollectionOrderChanges() {
        String reordered = GRAPH.replace("\"apiVersion\":\"voglander.vision.orchestration.v1\",\"id\":\"presence\",\"revision\":1",
                "\"revision\":1,\"id\":\"presence\",\"apiVersion\":\"voglander.vision.orchestration.v1\"")
            .replace("\"displayName\":\"Presence\",\"entryNode\":\"snap\"", "\"entryNode\":\"snap\",\"displayName\":\"Presence\"");
        assertEquals(new OrchestrationCompiler().compile(GRAPH).graphSha256(),
            new OrchestrationCompiler().compile(reordered).graphSha256());
    }

    @Test
    void rejectsPortCycleAndCasConflictWithStableCodes() {
        String invalidPort = GRAPH.replace("fromPort\":\"image\",\"toPort\":\"image\"", "fromPort\":\"wrong\",\"toPort\":\"image\"");
        var port = assertThrows(OrchestrationValidationException.class,
            () -> new OrchestrationCompiler().compile(invalidPort));
        assertEquals(OrchestrationErrorCode.ORCHESTRATION_PORT_INVALID, port.code());

        String cycle = GRAPH.replace("{\"from\":\"person\",\"to\":\"report\",\"fromPort\":\"result\",\"toPort\":\"result\"}",
            "{\"from\":\"person\",\"to\":\"asset\",\"fromPort\":\"result\",\"toPort\":\"image\"}");
        var cyclic = assertThrows(OrchestrationValidationException.class,
            () -> new OrchestrationCompiler().compile(cycle));
        assertEquals(OrchestrationErrorCode.ORCHESTRATION_PORT_INVALID, cyclic.code());

        var publisher = new OrchestrationReleasePublisher();
        publisher.publish("presence", 0, GRAPH);
        var cas = assertThrows(OrchestrationValidationException.class,
            () -> publisher.publish("presence", 0, GRAPH));
        assertEquals(OrchestrationErrorCode.ORCHESTRATION_RELEASE_CAS_CONFLICT, cas.code());
    }
}
