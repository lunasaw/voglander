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
}
