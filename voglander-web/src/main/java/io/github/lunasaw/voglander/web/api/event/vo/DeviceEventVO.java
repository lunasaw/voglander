package io.github.lunasaw.voglander.web.api.event.vo;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Exact 23-field wire VO for Device Perception Events V1.0 (§03, §06).
 * All nullable fields are explicitly serialized as JSON {@code null}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record DeviceEventVO(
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
