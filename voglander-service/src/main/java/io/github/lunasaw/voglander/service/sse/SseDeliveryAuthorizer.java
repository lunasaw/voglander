package io.github.lunasaw.voglander.service.sse;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.Decision;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ResourceTarget;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.SessionPrincipal;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.service.event.DeviceEventQueryService;

/**
 * Shared local/Redis delivery authorization decision for an authenticated SSE subscription.
 * <p>
 * Preserves legacy exact/dotted-prefix topic matching for non-event topics (API-01), while enforcing
 * exact-topic subscription, active/unexpired JWT session ({@code sid}), {@code Device:Device:Query},
 * and historical registration resource ACL on {@code event.created}/{@code event.updated} frames
 * (§06, E13, E27, E28).
 * </p>
 */
@Component
public class SseDeliveryAuthorizer {

    public enum DeliveryDecision {
        ALLOW,
        DROP,
        DISCONNECT
    }

    private final EventResourceAuthorizer eventResourceAuthorizer;
    private final DeviceEventManager deviceEventManager;
    private final Clock clock;

    /** Legacy zero-arg constructor preserved for existing unit tests without device-event ACL beans. */
    public SseDeliveryAuthorizer() {
        this(null, null, Clock.systemUTC());
    }

    public SseDeliveryAuthorizer(EventResourceAuthorizer eventResourceAuthorizer, Clock clock) {
        this(eventResourceAuthorizer, null, clock);
    }

    @Autowired
    public SseDeliveryAuthorizer(@Autowired(required = false) EventResourceAuthorizer eventResourceAuthorizer,
                                 @Autowired(required = false) DeviceEventManager deviceEventManager) {
        this(eventResourceAuthorizer, deviceEventManager, Clock.systemUTC());
    }

    public SseDeliveryAuthorizer(EventResourceAuthorizer eventResourceAuthorizer,
                                 DeviceEventManager deviceEventManager,
                                 Clock clock) {
        this.eventResourceAuthorizer = eventResourceAuthorizer;
        this.deviceEventManager = deviceEventManager;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public boolean allow(SseSubscriptionContext context, SseEvent event) {
        if (context == null || event == null || event.getTopic() == null) {
            return false;
        }
        if (isDeviceEventTopic(event.getTopic())) {
            return decideDeviceEvent(context, event) == DeliveryDecision.ALLOW;
        }
        return matchesLegacyTopic(context.getTopics(), event.getTopic());
    }

    public DeliveryDecision decide(SseSubscriptionContext context, SseEvent event) {
        if (context == null || event == null || event.getTopic() == null) {
            return DeliveryDecision.DROP;
        }
        if (!isDeviceEventTopic(event.getTopic())) {
            // Delegate through allow(...) so existing Mockito spies verifying allow(...) remain compatible.
            return allow(context, event) ? DeliveryDecision.ALLOW : DeliveryDecision.DROP;
        }
        return decideDeviceEvent(context, event);
    }

    /**
     * Evaluates whether an event-subscribed SSE connection should be actively closed and evicted
     * during periodic heartbeat because its JWT session has expired or been revoked (E28).
     * Never disconnects legacy connections that do not subscribe to device perception events.
     */
    public boolean shouldDisconnectOnHeartbeat(SseSubscriptionContext context) {
        if (context == null || !context.subscribesDeviceEvents() || eventResourceAuthorizer == null) {
            return false;
        }
        Optional<SessionPrincipal> principalOpt = context.toSessionPrincipal();
        if (principalOpt.isEmpty()) {
            return true;
        }
        SessionPrincipal principal = principalOpt.get();
        if (!principal.expiresAt().isAfter(clock.instant())) {
            return true;
        }
        return !eventResourceAuthorizer.isSessionActive(principal);
    }

    public static boolean isDeviceEventTopic(String topic) {
        return DeviceEventCommittedAppEvent.EVENT_CREATED_TOPIC.equals(topic)
            || DeviceEventCommittedAppEvent.EVENT_UPDATED_TOPIC.equals(topic);
    }

    private DeliveryDecision decideDeviceEvent(SseSubscriptionContext context, SseEvent event) {
        Set<String> subscribed = context.getTopics();
        // Device event topics require exact subscription; prefix/wildcard matching is forbidden (§06).
        if (subscribed == null || !subscribed.contains(event.getTopic())) {
            return DeliveryDecision.DROP;
        }
        if (eventResourceAuthorizer == null) {
            return DeliveryDecision.DROP;
        }
        Optional<SessionPrincipal> principalOpt = context.toSessionPrincipal();
        if (principalOpt.isEmpty()) {
            return DeliveryDecision.DISCONNECT;
        }
        SessionPrincipal principal = principalOpt.get();
        if (!principal.expiresAt().isAfter(clock.instant())
                || !eventResourceAuthorizer.isSessionActive(principal)) {
            return DeliveryDecision.DISCONNECT;
        }

        Optional<ResourceTarget> targetOpt = resolveResourceTarget(event.getAuthTarget());
        if (targetOpt.isEmpty()) {
            return DeliveryDecision.DROP;
        }
        Decision decision = eventResourceAuthorizer.authorize(
            principal, DeviceEventQueryService.REQUIRED_PERMISSION, targetOpt.get());
        return decision == Decision.ALLOW ? DeliveryDecision.ALLOW : DeliveryDecision.DROP;
    }

    private Optional<ResourceTarget> resolveResourceTarget(SseEvent.EventAuthTarget authTarget) {
        if (authTarget == null) {
            return Optional.empty();
        }
        if (deviceEventManager != null && StringUtils.hasText(authTarget.getSourceId())) {
            return deviceEventManager.findSourceResourceTarget(authTarget.getSourceId());
        }
        if (!StringUtils.hasText(authTarget.getSiteId()) || !StringUtils.hasText(authTarget.getRegistrationId())) {
            return Optional.empty();
        }
        String channelRegId = StringUtils.hasText(authTarget.getChannelRegistrationId())
            ? authTarget.getChannelRegistrationId() : null;
        return Optional.of(new ResourceTarget(authTarget.getSiteId(), authTarget.getRegistrationId(), channelRegId));
    }

    private boolean matchesLegacyTopic(Set<String> subscribed, String topic) {
        if (subscribed == null || topic == null) return false;
        if (subscribed.contains(topic)) return true;
        for (String candidate : subscribed) {
            if (candidate != null && !candidate.isEmpty() && topic.startsWith(candidate + ".")) return true;
        }
        return false;
    }
}
