package io.github.lunasaw.voglander.service.sse;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import lombok.extern.slf4j.Slf4j;

/**
 * Bridges committed Device Perception Event V1.0 public changes ({@code CREATED} / {@code UPDATED})
 * to {@link SseEventBus} (§06, E28).
 * <p>
 * {@code DeviceEventManager} publishes {@link DeviceEventCommittedAppEvent} strictly inside
 * {@code TransactionSynchronization.afterCommit}. Wire {@code data:} contains strictly three fields
 * ({@code eventId}, {@code eventType}, decimal string {@code revision}); internal resource ACL
 * metadata travels separately on {@link SseEvent#getAuthTarget()} and never appears in wire {@code data:}.
 * </p>
 */
@Slf4j
@Component
public class DeviceEventSseBridge {

    private final LongAdder publicationFailures = new LongAdder();
    private final SseEventBus sseEventBus;
    private final DeviceEventSseDeploymentGuard deploymentGuard;

    public DeviceEventSseBridge(SseEventBus sseEventBus) {
        this(sseEventBus, null);
    }

    @Autowired
    public DeviceEventSseBridge(SseEventBus sseEventBus,
                                @Autowired(required = false) DeviceEventSseDeploymentGuard deploymentGuard) {
        this.sseEventBus = Objects.requireNonNull(sseEventBus, "sseEventBus must not be null");
        this.deploymentGuard = deploymentGuard;
    }

    public long publicationFailureCount() {
        return publicationFailures.sum();
    }

    @EventListener
    public void onCommitted(DeviceEventCommittedAppEvent event) {
        if (event == null) {
            return;
        }
        if (deploymentGuard != null && !deploymentGuard.isEventSsePermitted()) {
            log.warn("Device perception event SSE suppressed by deployment guard: topic={}, eventId={}, revision={}",
                event.sseTopic(), event.eventId(), event.revision());
            return;
        }
        try {
            sseEventBus.publish(toSseEvent(event));
        } catch (RuntimeException ex) {
            publicationFailures.increment();
            // §06 & E28: SSE publish failure must never throw back into callers or roll back committed events.
            log.warn("Device perception event SSE publish failed: topic={}, eventId={}, revision={}, error={}",
                event.sseTopic(), event.eventId(), event.revision(), ex.getClass().getSimpleName());
        }
    }

    public static SseEvent toSseEvent(DeviceEventCommittedAppEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        Map<String, String> payload = new LinkedHashMap<>(4);
        payload.put("eventId", event.eventId());
        payload.put("eventType", event.eventType());
        payload.put("revision", Long.toString(event.revision()));

        SseEvent.EventAuthTarget authTarget = new SseEvent.EventAuthTarget(
            event.sourceId(),
            event.siteId(),
            event.registrationId(),
            event.channelRegistrationId()
        );
        return new SseEvent(
            event.sseTopic(),
            event.sseEventId(),
            Collections.unmodifiableMap(payload),
            authTarget
        );
    }
}
