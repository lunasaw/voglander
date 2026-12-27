package io.github.lunasaw.voglander.common.event;

import java.util.Objects;

/**
 * Spring application event published strictly in {@code TransactionSynchronization.afterCommit}
 * when a Device Perception Event V1.0 public change ({@code CREATED} or {@code UPDATED}) has committed.
 * Consumed by the PR-6 SSE bridge to emit {@code event.created} / {@code event.updated} frames.
 */
public record DeviceEventCommittedAppEvent(
    String eventId,
    String eventType,
    long revision,
    ChangeType changeType,
    String sourceId,
    String siteId,
    String registrationId,
    String channelRegistrationId
) {
    public static final String MOTION_DETECTED_EVENT_TYPE = "motion.detected";
    public static final String MOTION_DETECTED_EVENT_NAME = "移动侦测";
    public static final String SOURCE_TYPE_DEVICE = "DEVICE";
    public static final String TIME_SOURCE_DEVICE = "DEVICE";
    public static final String TIME_SOURCE_RECEIVED = "RECEIVED";
    public static final String EVENT_TOPIC_NAMESPACE = "event";
    public static final String EVENT_CREATED_TOPIC = "event.created";
    public static final String EVENT_UPDATED_TOPIC = "event.updated";

    public enum ChangeType {
        CREATED,
        UPDATED
    }

    public String sseTopic() {
        return changeType == ChangeType.CREATED ? EVENT_CREATED_TOPIC : EVENT_UPDATED_TOPIC;
    }

    public String sseEventId() {
        return eventId + ":" + revision;
    }

    public DeviceEventCommittedAppEvent {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        if (revision < 1) {
            throw new IllegalArgumentException("revision must be >= 1");
        }
        Objects.requireNonNull(changeType, "changeType must not be null");
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (siteId == null || siteId.isBlank()) {
            throw new IllegalArgumentException("siteId must not be blank");
        }
        if (registrationId == null || registrationId.isBlank()) {
            throw new IllegalArgumentException("registrationId must not be blank");
        }
        if (channelRegistrationId != null && channelRegistrationId.isBlank()) {
            throw new IllegalArgumentException("channelRegistrationId must not be blank when present");
        }
    }
}
