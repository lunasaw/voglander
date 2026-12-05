package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.sse.SseSubscriptionContext;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@EnabledIfSystemProperty(named = "onvif.ptz.simulator.jar", matches = ".+")
class OnvifLabControlParityTest {
    @Test
    void releasedIndependentSimulatorUsesProductControlsAndIsPrivate() {
        var network = new OnvifNetwork("127.0.0.1/32");
        var published = new CopyOnWriteArrayList<SseEvent>();
        SseEventBus bus = new SseEventBus() {
            @Override public SseEmitter register(SseSubscriptionContext context) { throw new UnsupportedOperationException(); }
            @Override public void publish(SseEvent event) { published.add(event); }
            @Override public void publishLocal(SseEvent event) { throw new UnsupportedOperationException(); }
        };
        var lab = new OnvifLab(network, new OnvifSoap(network), bus, new OnvifPtz(network), new OnvifEventService(network), null, null, "zlm-lab",
            System.getProperty("onvif.ptz.simulator.jar"), "rtsp://127.0.0.1:18554/live/test-main", "rtsp://127.0.0.1:18554/live/test-sub");
        try {
            assertTrue(lab.start("owner").owned());
            assertEquals(404, assertThrows(ResponseStatusException.class, () -> lab.verifyControls("other")).getStatusCode().value());
            assertEquals(Map.of("ptzMovementAndStop", true, "presetLifecycle", true, "pullPointLifecycle", true),
                lab.verifyControls("owner"));
            assertTrue(published.size() >= 3);
            assertTrue(published.stream().filter(e -> "onviflab.trace".equals(e.getTopic()))
                .allMatch(e -> "owner".equals(((Map<?, ?>)e.getData()).get("actorId"))));
        } finally {
            lab.shutdown();
        }
    }
}
