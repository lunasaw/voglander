package io.github.lunasaw.voglander.client.domain.event;

import java.time.ZoneId;
import java.util.Objects;

/**
 * Authoritative event source registration identity and frozen device timezone resolved by {@code EventSourceRegistry}.
 */
public record ResolvedEventSource(
    String siteId,
    String protocol,
    String deviceId,
    String channelId,
    String registrationId,
    String channelRegistrationId,
    long authVersion,
    ZoneId deviceTimeZone,
    RegistrationStatus status
) {
    public ResolvedEventSource {
        requireNonBlank(siteId, "siteId");
        requireNonBlank(protocol, "protocol");
        requireNonBlank(deviceId, "deviceId");
        requireNonBlank(registrationId, "registrationId");
        Objects.requireNonNull(status, "status must not be null");
        if (authVersion < 1) {
            throw new IllegalArgumentException("authVersion must be >= 1");
        }
        if ((channelId == null) != (channelRegistrationId == null)) {
            throw new IllegalArgumentException("channelId and channelRegistrationId must both be null or both non-null");
        }
        if (channelId != null) {
            requireNonBlank(channelId, "channelId");
            requireNonBlank(channelRegistrationId, "channelRegistrationId");
        }
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
