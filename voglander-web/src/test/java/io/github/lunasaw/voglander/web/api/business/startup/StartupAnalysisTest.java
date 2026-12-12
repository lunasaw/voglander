package io.github.lunasaw.voglander.web.api.business.startup;

import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StartupAnalysisTest {
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");

    @Test void notConfiguredStartingStaleAndPartialDiffer() {
        assertEquals(StartupAnalysis.State.NOT_CONFIGURED,
            StartupAnalysis.mediaState(List.of(), NOW, NOW).status());
        assertEquals(StartupAnalysis.State.STARTING,
            StartupAnalysis.mediaState(List.of(node(0, null)), NOW.minusSeconds(10), NOW).status());
        var stale = StartupAnalysis.mediaState(List.of(node(1, NOW.minusSeconds(100).toEpochMilli())), NOW.minusSeconds(100), NOW);
        assertEquals("HEARTBEAT_STALE", stale.reason());
        assertEquals(StartupAnalysis.State.DOWN, stale.status());
        var partial = StartupAnalysis.mediaState(List.of(node(0, null), node(1, NOW.toEpochMilli())), NOW.minusSeconds(100), NOW);
        assertEquals("HEARTBEAT_PARTIAL", partial.reason());
        assertEquals(2, partial.configuredCount());
        assertEquals(1, partial.healthyCount());
    }

    @Test void onlyCurrentRealHeartbeatAllowsUpAndHandlesSecondsAndMilliseconds() {
        var healthy = StartupAnalysis.mediaState(List.of(node(1, NOW.getEpochSecond()), node(1, NOW.toEpochMilli())),
            NOW.minusSeconds(100), NOW);
        assertEquals(StartupAnalysis.State.UP, healthy.status());
        assertEquals(2, healthy.healthyCount());
        assertEquals("HEARTBEAT_STALE", StartupAnalysis.mediaState(List.of(node(1, NOW.plusSeconds(60).toEpochMilli())),
            NOW.minusSeconds(100), NOW).reason());
        assertEquals("HEARTBEAT_STALE", StartupAnalysis.mediaState(List.of(node(0, NOW.toEpochMilli())),
            NOW.minusSeconds(100), NOW).reason());
    }

    private static MediaNodeDTO node(int status, Long keepalive) {
        var node = new MediaNodeDTO();
        node.setStatus(status);
        node.setKeepalive(keepalive);
        return node;
    }

    @Test void independentChecks(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        String file = dir.resolve("map").toString();
        var a = new io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings("", "", file, "a".repeat(32));
        var b = new io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings("", "", file, "b".repeat(32));
        a.save("fixture_browser", "c".repeat(32));
        check(new StartupAnalysis(null, null, null, null, a, true), StartupAnalysis.Id.AMAP_BASEMAP, StartupAnalysis.State.CONFIGURED);
        check(new StartupAnalysis(null, null, null, null, b, false), StartupAnalysis.Id.AMAP_BASEMAP, StartupAnalysis.State.DISABLED);
        var analysis = new StartupAnalysis(null, null, null, null, b, true);
        check(analysis, StartupAnalysis.Id.AMAP_ROUTING, StartupAnalysis.State.NOT_CONFIGURED);
        b.saveRouteServiceKey("d".repeat(32));
        check(analysis, StartupAnalysis.Id.AMAP_ROUTING, StartupAnalysis.State.CONFIGURED);
        check(analysis, StartupAnalysis.Id.AMAP_BASEMAP, StartupAnalysis.State.NOT_CONFIGURED);
    }

    private void check(StartupAnalysis analysis, StartupAnalysis.Id id, StartupAnalysis.State state) {
        StartupAnalysis.Item item = org.springframework.test.util.ReflectionTestUtils.invokeMethod(analysis, "observe", id);
        assertEquals(state, item.status());
    }
}
