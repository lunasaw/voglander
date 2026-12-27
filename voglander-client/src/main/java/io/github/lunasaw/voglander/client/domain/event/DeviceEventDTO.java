package io.github.lunasaw.voglander.client.domain.event;

/**
 * Read-only wire-aligned DTO for Device Perception Events V1.0 (§03).
 * All timestamps are truncated 64-bit Unix milliseconds ({@code *Time}) and nullable fields remain explicit {@code null}.
 */
public record DeviceEventDTO(
    String eventId,
    String eventType,
    String eventName,
    String eventMode,
    String status,
    String revision,
    String sourceType,
    String protocol,
    String deviceId,
    String channelId,
    String deviceName,
    String channelName,
    String sourceKey,
    String originalType,
    Long occurredTime,
    String timeSource,
    long receivedTime,
    long updatedTime,
    Long lastObservedTime,
    Long endedTime,
    Long durationMs,
    String description,
    String sourceLevel
) {}
