package io.github.lunasaw.voglander.web.api.runtime;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.invokeMethod;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysis;
import io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysisController;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings;
import io.github.lunasaw.voglander.web.config.ProtocolLabRuntimeSettings;
import java.sql.Connection;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Only the read-only startup-analysis and session steps of these Apifox workflows. */
class StartupProbeWorkflowContractTest extends WorkflowReplay {
    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final ProtocolLabRuntimeSettings protocol = mock(ProtocolLabRuntimeSettings.class);
    private final StartupAnalysis analysis;

    StartupProbeWorkflowContractTest() throws Exception {
        super("probes-287.json", "5c77afa05d3b5930f6c7511ea2c64d1d9ec7b2babc3c0f9a6f384dd31115aaf8");
        var providers = new StaticListableBeanFactory();
        providers.addBean("db", source);
        when(source.getConnection()).thenReturn(connection);
        when(connection.isValid(1)).thenReturn(true);
        when(nodes.getEnabledNodes()).thenReturn(List.of());
        var maps = mock(AmapBusinessSettings.class);
        when(maps.routeServiceKey()).thenReturn("");
        analysis = new StartupAnalysis(providers.getBeanProvider(DataSource.class),
            providers.getBeanProvider(StringRedisTemplate.class), nodes, protocol, maps, false);
    }

    @Override
    void before(int scenario, JsonNode step, MockHttpServletRequestBuilder request) {
        if (step.get("step").intValue() != 1) return;
        when(protocol.available()).thenReturn(scenario != 9147994);
        when(protocol.active()).thenReturn(scenario == 9147973);
        var previous = analysis.snapshot().items();
        analysis.refresh();
        await().atMost(5, TimeUnit.SECONDS).until(() -> analysis.snapshot().items().stream()
            .allMatch(row -> row.observedAt() != null && !previous.contains(row)));
    }

    @Override
    void check(int scenario, JsonNode step, JsonNode body) {
        JsonNode data = body.required("data");
        Instant observed = Instant.parse(data.required("observedAt").asText());
        var ids = new HashSet<String>();
        var expected = step.required("ids");
        assertEquals(expected.size(), data.required("items").size());
        for (var row : data.required("items")) {
            String id = row.required("id").asText();
            assertTrue(ids.add(id));
            assertEquals(6, row.size());
            String status = row.required("status").asText();
            assertTrue(Set.of("UP", "STARTING", "DOWN", "NOT_CONFIGURED", "DISABLED", "CONFIGURED").contains(status));
            assertTrue(row.required("reason").asText().matches("[A-Z_]+"));
            assertFalse(Instant.parse(row.required("observedAt").asText()).isAfter(observed));
            if ("zlm".equals(id)) {
                assertEquals(0, row.required("configuredCount").intValue());
                assertEquals(0, row.required("healthyCount").intValue());
                assertTrue(row.get("configuredCount").isIntegralNumber() && row.get("healthyCount").isIntegralNumber());
            } else {
                assertTrue(row.required("configuredCount").isNull() && row.required("healthyCount").isNull());
            }
            switch (id) {
                case "database" -> {
                    assertEquals("UP", status);
                    assertEquals("PROBE_OK", row.get("reason").asText());
                }
                case "redis", "zlm", "amapRouting" -> assertEquals("NOT_CONFIGURED", status);
                case "amapBasemap" -> assertEquals("DISABLED", status);
                case "protocolLab" -> step.required("protocol").fields().forEachRemaining(entry ->
                    assertEquals(entry.getValue(), row.required(entry.getKey())));
                default -> fail(id);
            }
        }
        for (var name : expected) assertTrue(ids.contains(name.asText()));
    }

    @Override
    void binary(String id, JsonNode step, MockHttpServletResponse response) {
        fail(id);
    }

    @Test
    void passiveSnapshotsRespectAvailabilityAndNeverReprobeOnRead() throws Exception {
        try {
            run(List.of(advised(new StartupAnalysisController(auth, analysis))), 9147973, 9147981, 9147994);
            assertEquals(13, calls.size());
            verify(source, times(3)).getConnection();
            verify(connection, times(3)).isValid(1);
            verify(connection, times(3)).close();
            verify(nodes, times(3)).getEnabledNodes();
        } finally {
            invokeMethod(analysis, "stop");
        }
    }
}
