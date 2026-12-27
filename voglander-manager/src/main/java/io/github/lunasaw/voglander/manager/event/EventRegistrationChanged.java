package io.github.lunasaw.voglander.manager.event;

/**
 * Local invalidation hint after commit. The receiver must reauthenticate before binding another generation.
 * Removal and rotation refer to the old ID. Catalog additions refer to the newly committed ID.
 */
public record EventRegistrationChanged(String siteId, String protocol, String deviceId, String registrationId,
                                       String channelId, String channelRegistrationId) {
    @Override
    public String toString() {
        return "EventRegistrationChanged[protocol=" + protocol + ", channel=" + (channelId != null) + "]";
    }
}
