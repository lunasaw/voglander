package io.github.lunasaw.voglander.client.domain.event;

/**
 * Immutable read-only page query parameters for Device Perception Events V1.0.
 */
public record DeviceEventQueryDTO(
    String siteId,
    String deviceId,
    String channelId,
    String protocol,
    String eventType,
    String eventMode,
    String status,
    Long fromMs,
    Long toMs,
    int page,
    int size
) {
    public DeviceEventQueryDTO {
        if (page < 1) {
            throw new IllegalArgumentException("page must be >= 1");
        }
        if (size < 1) {
            throw new IllegalArgumentException("size must be >= 1");
        }
    }
}
