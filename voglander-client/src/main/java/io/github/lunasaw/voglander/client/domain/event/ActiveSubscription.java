package io.github.lunasaw.voglander.client.domain.event;

import java.time.Instant;
import java.util.Objects;

/**
 * Snapshot of an active system-level subscription lease (used by ONVIF V1 starting in PR-7).
 */
public record ActiveSubscription(
    String sourceId,
    String subscriptionEpoch,
    String holderNodeId,
    Instant leaseExpiresAt
) {
    public ActiveSubscription {
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (subscriptionEpoch == null || subscriptionEpoch.isBlank()) {
            throw new IllegalArgumentException("subscriptionEpoch must not be blank");
        }
        if (holderNodeId == null || holderNodeId.isBlank()) {
            throw new IllegalArgumentException("holderNodeId must not be blank");
        }
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt must not be null");
    }
}
