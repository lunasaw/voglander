package io.github.lunasaw.voglander.client.service.event;

import java.util.Optional;

import io.github.lunasaw.voglander.client.domain.event.ActiveSubscription;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionWrite;

/**
 * Registry contract for site identity, generational device/channel registration identity,
 * frozen device timezone, and active system-level subscription leases.
 */
public interface EventSourceRegistry {

    /**
     * Returns the configured and validated single-site identifier, or {@link Optional#empty()} if unset or invalid.
     */
    Optional<String> currentSiteId();

    /**
     * Resolves an exact historical or active registration generation by device/channel and registration IDs.
     * Preserved {@code RETIRED} and {@code DELETED} generations remain resolvable for historical readback and ACL;
     * writers must verify {@code status == ACTIVE} and {@code authVersion}.
     */
    Optional<ResolvedEventSource> resolveEventSource(String deviceId, String channelId,
                                                     String registrationId, String channelRegistrationId);

    /**
     * Resolve the exact generation for a write in the calling transaction. Persistent registries
     * lock the parent and then the child until commit. Immutable adapters retain their read contract.
     */
    default Optional<ResolvedEventSource> resolveEventSourceForUpdate(String deviceId, String channelId,
                                                                      String registrationId, String channelRegistrationId) {
        return resolveEventSource(deviceId, channelId, registrationId, channelRegistrationId);
    }

    /**
     * Resolves the currently {@code ACTIVE} registration generation for the given canonical protocol, device, and optional channel.
     */
    Optional<ResolvedEventSource> resolveCurrentEventSource(String protocol, String deviceId, String channelId);

    /** Optional pre-approved adapter scope for id1. Ordinary registrations have no such capability. */
    default Optional<String> approvedGbNotificationScope(ResolvedEventSource source) {
        return Optional.empty();
    }

    /** Only a persisted source ID can be used for this read-only lookup. */
    Optional<ActiveSubscription> currentSubscription(String sourceId);

    /** Only the trusted formal adapter has a permit. The default registry grants no write authority. */
    default Optional<SubscriptionWrite.Window> authorizeSubscription(SubscriptionWrite write) {
        return Optional.empty();
    }

    /** Fence earlier deliveries atomically with a confirmed property deletion in the current transaction. */
    default boolean rotateAfterDeletion(SubscriptionPermit permit) {
        return false;
    }
}
