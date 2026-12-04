package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.service.sse.SseDeliveryAuthorizer;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseSubscriptionContext;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class OnvifLabSseIsolationTest {
    @Test
    void labEventsAreVisibleOnlyToTheOwnerWithoutBreakingOtherNamespaces() {
        var authorizer = new SseDeliveryAuthorizer();
        var owner = SseSubscriptionContext.authorized("42", Set.of("onviflab", "device"));
        var other = SseSubscriptionContext.authorized("43", Set.of("onviflab"));
        var trace = new SseEvent("onviflab.trace", Map.of("actorId", "42", "step", "GetProfiles"));
        assertTrue(authorizer.allow(owner, trace));
        assertFalse(authorizer.allow(other, trace));
        assertFalse(authorizer.allow(owner, new SseEvent("onviflab.trace", Map.of("step", "GetProfiles"))));
        assertTrue(authorizer.allow(owner, new SseEvent("device.online", Map.of("deviceId", "gb1"))));
    }
}
