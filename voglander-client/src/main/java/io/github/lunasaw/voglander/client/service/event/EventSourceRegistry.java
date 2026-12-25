package io.github.lunasaw.voglander.client.service.event;

import java.util.Optional;

import io.github.lunasaw.voglander.client.domain.event.ActiveSubscription;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;

/**
 * Read-only registry contract for site identity, generational device/channel registration identity,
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
     * Resolves the currently {@code ACTIVE} registration generation for the given canonical protocol, device, and optional channel.
     */
    Optional<ResolvedEventSource> resolveCurrentEventSource(String protocol, String deviceId, String channelId);

    /**
     * Resolves the currently active system-level subscription lease for a source.
     * Fail-closed ({@link Optional#empty()}) until cross-node ONVIF subscription leases are delivered.
     */
    Optional<ActiveSubscription> currentSubscription(String sourceId);
}
