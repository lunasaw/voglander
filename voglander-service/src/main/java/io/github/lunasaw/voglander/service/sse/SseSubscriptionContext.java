package io.github.lunasaw.voglander.service.sse;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.util.StringUtils;

import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.SessionPrincipal;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import lombok.Value;

/** Immutable authenticated subscription retained only for one SSE connection. */
@Value
public class SseSubscriptionContext {
    String emitterId;
    String userId;
    Set<String> topics;
    String sessionId;
    Instant expiresAt;

    public static SseSubscriptionContext authorized(String userId, Set<String> topics) {
        return authorized(userId, topics, null, null);
    }

    public static SseSubscriptionContext authorized(String userId, Set<String> topics,
                                                    String sessionId, Instant expiresAt) {
        if (!StringUtils.hasText(userId)) throw invalidSubscription();
        Set<String> normalized = normalize(topics);
        String normalizedSessionId = StringUtils.hasText(sessionId) ? sessionId.trim() : null;
        return new SseSubscriptionContext(UUID.randomUUID().toString(), userId, normalized,
            normalizedSessionId, expiresAt);
    }

    public boolean subscribesDeviceEvents() {
        return topics != null && (topics.contains(DeviceEventCommittedAppEvent.EVENT_CREATED_TOPIC)
            || topics.contains(DeviceEventCommittedAppEvent.EVENT_UPDATED_TOPIC));
    }

    public Optional<SessionPrincipal> toSessionPrincipal() {
        if (!StringUtils.hasText(sessionId) || expiresAt == null || !StringUtils.hasText(userId)) {
            return Optional.empty();
        }
        try {
            long uid = Long.parseLong(userId);
            if (uid < 1) {
                return Optional.empty();
            }
            return Optional.of(new SessionPrincipal(uid, sessionId, expiresAt));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    private static Set<String> normalize(Set<String> topics) {
        if (topics == null || topics.isEmpty()) throw invalidSubscription();
        Set<String> result = new LinkedHashSet<>();
        for (String topic : topics) if (StringUtils.hasText(topic)) result.add(topic.trim());
        if (result.isEmpty()) throw invalidSubscription();
        return Collections.unmodifiableSet(result);
    }

    private static ServiceException invalidSubscription() {
        return new ServiceException(ServiceExceptionEnum.SSE_TOPIC_INVALID);
    }
}
