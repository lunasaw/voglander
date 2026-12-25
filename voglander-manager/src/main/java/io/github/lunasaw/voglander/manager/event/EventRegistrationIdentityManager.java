package io.github.lunasaw.voglander.manager.event;

import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.client.domain.event.ActiveSubscription;
import io.github.lunasaw.voglander.client.domain.event.RegistrationStatus;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.service.event.EventSourceRegistry;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore.ChannelRegistrationRow;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore.DeviceRegistrationRow;

/**
 * Manages generational device and channel registration identities and frozen device timezones.
 * Implements {@link EventSourceRegistry} with strict fail-closed semantics when {@code voglander.site-id}
 * is unset or invalid.
 */
@Component
public class EventRegistrationIdentityManager implements EventSourceRegistry {

    public static final String PROTOCOL_GB28181 = "GB28181";
    public static final String PROTOCOL_ONVIF = "ONVIF";
    public static final String REGISTRATION_IDENTITY_UNAVAILABLE = "REGISTRATION_IDENTITY_UNAVAILABLE";

    private static final int MAX_DEVICE_OR_CHANNEL_ID_LENGTH = 64;
    private static final int MAX_TIME_ZONE_LENGTH = 64;

    private final EventRegistrationIdentityStore store;
    private final EventPlatformProperties properties;
    private final Clock clock;

    @Autowired
    public EventRegistrationIdentityManager(EventRegistrationIdentityStore store,
                                            EventPlatformProperties properties) {
        this(store, properties, Clock.systemUTC());
    }

    public EventRegistrationIdentityManager(EventRegistrationIdentityStore store,
                                            EventPlatformProperties properties,
                                            Clock clock) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public Optional<String> currentSiteId() {
        return properties.validatedSiteId();
    }

    @Override
    public Optional<ActiveSubscription> currentSubscription(String sourceId) {
        // Fail-closed until PR-7 delivers cross-node system-level ONVIF subscription leases.
        return Optional.empty();
    }

    @Override
    public Optional<ResolvedEventSource> resolveCurrentEventSource(String protocol, String deviceId, String channelId) {
        Optional<String> siteOpt = currentSiteId();
        if (siteOpt.isEmpty() || !isValidProtocol(protocol) || !isValidIdentifier(deviceId)) {
            return Optional.empty();
        }
        if (channelId != null && !isValidIdentifier(channelId)) {
            return Optional.empty();
        }
        String siteId = siteOpt.get();
        Optional<DeviceRegistrationRow> deviceOpt = store.findActiveDevice(siteId, protocol, deviceId);
        if (deviceOpt.isEmpty()) {
            return Optional.empty();
        }
        DeviceRegistrationRow device = deviceOpt.get();
        if (channelId == null) {
            return Optional.of(toResolvedSource(device, null));
        }
        Optional<ChannelRegistrationRow> channelOpt = store.findActiveChannel(siteId, device.registrationId(), channelId);
        return channelOpt.map(channel -> toResolvedSource(device, channel));
    }

    @Override
    public Optional<ResolvedEventSource> resolveEventSource(String deviceId, String channelId,
                                                            String registrationId, String channelRegistrationId) {
        Optional<String> siteOpt = currentSiteId();
        if (siteOpt.isEmpty() || !isValidIdentifier(deviceId) || !EventUtcTimestamps.isValidId32(registrationId)) {
            return Optional.empty();
        }
        if ((channelId == null) != (channelRegistrationId == null)) {
            return Optional.empty();
        }
        String siteId = siteOpt.get();
        Optional<DeviceRegistrationRow> deviceOpt = store.findDeviceByRegistrationId(siteId, registrationId);
        if (deviceOpt.isEmpty() || !deviceOpt.get().deviceId().equals(deviceId)) {
            return Optional.empty();
        }
        DeviceRegistrationRow device = deviceOpt.get();
        if (channelId == null) {
            return Optional.of(toResolvedSource(device, null));
        }
        if (!isValidIdentifier(channelId) || !EventUtcTimestamps.isValidId32(channelRegistrationId)) {
            return Optional.empty();
        }
        Optional<ChannelRegistrationRow> channelOpt = store.findChannelByRegistrationId(siteId, channelRegistrationId);
        if (channelOpt.isEmpty()) {
            return Optional.empty();
        }
        ChannelRegistrationRow channel = channelOpt.get();
        if (!channel.registrationId().equals(registrationId)
                || !channel.deviceId().equals(deviceId)
                || !channel.channelId().equals(channelId)
                || !channel.protocol().equals(device.protocol())) {
            return Optional.empty();
        }
        return Optional.of(toResolvedSource(device, channel));
    }

    /**
     * Post-lock verification hook for event writers (PR-4): confirms that the exact registration generation
     * (and optional channel generation) is still {@code ACTIVE} at the expected {@code authVersion}.
     */
    public boolean verifyActiveRegistration(String registrationId, String channelRegistrationId, long expectedAuthVersion) {
        Optional<String> siteOpt = currentSiteId();
        if (siteOpt.isEmpty() || expectedAuthVersion < 1 || !EventUtcTimestamps.isValidId32(registrationId)) {
            return false;
        }
        String siteId = siteOpt.get();
        Optional<DeviceRegistrationRow> deviceOpt = store.findDeviceByRegistrationId(siteId, registrationId);
        if (deviceOpt.isEmpty() || !RegistrationStatus.ACTIVE.name().equals(deviceOpt.get().status())) {
            return false;
        }
        DeviceRegistrationRow device = deviceOpt.get();
        if (channelRegistrationId == null) {
            return device.authVersion() == expectedAuthVersion;
        }
        if (!EventUtcTimestamps.isValidId32(channelRegistrationId)) {
            return false;
        }
        Optional<ChannelRegistrationRow> channelOpt = store.findChannelByRegistrationId(siteId, channelRegistrationId);
        if (channelOpt.isEmpty()) {
            return false;
        }
        ChannelRegistrationRow channel = channelOpt.get();
        return RegistrationStatus.ACTIVE.name().equals(channel.status())
            && channel.registrationId().equals(registrationId)
            && effectiveAuthVersion(device, channel) == expectedAuthVersion;
    }

    /**
     * Synchronizes a device registration generation.
     * Preserves {@code registrationId} when the stable endpoint fingerprint is unchanged; atomically retires
     * the old generation and its active child channels and mints a fresh {@code registrationId} when the
     * endpoint fingerprint or frozen timezone changes.
     */
    @Transactional(rollbackFor = Exception.class)
    public ResolvedEventSource syncDeviceRegistration(String protocol, String deviceId,
                                                      String endpointFingerprint, ZoneId initialTimeZone) {
        String siteId = requireSiteId();
        validateProtocol(protocol);
        validateIdentifier(deviceId, "deviceId");
        String normalizedFp = normalizeFingerprint(endpointFingerprint, "endpointFingerprint");
        String normalizedZone = normalizeTimeZone(initialTimeZone);
        String now = EventUtcTimestamps.format(clock.instant());

        Optional<DeviceRegistrationRow> existingOpt = store.findActiveDevice(siteId, protocol, deviceId);
        if (existingOpt.isEmpty()) {
            DeviceRegistrationRow created = insertActiveDevice(siteId, protocol, deviceId, normalizedFp, normalizedZone, now);
            return toResolvedSource(created, null);
        }

        DeviceRegistrationRow existing = existingOpt.get();
        boolean fingerprintChanged = !existing.endpointFingerprint().equals(normalizedFp);
        boolean frozenZoneChanged = normalizedZone != null
            && existing.timeZone() != null
            && !existing.timeZone().equals(normalizedZone);

        if (fingerprintChanged || frozenZoneChanged) {
            String targetZone = normalizedZone != null ? normalizedZone : existing.timeZone();
            DeviceRegistrationRow rotated = retireAndMintDevice(existing, normalizedFp, targetZone, now);
            return toResolvedSource(rotated, null);
        }

        if (existing.timeZone() == null && normalizedZone != null) {
            int updated = store.freezeDeviceTimeZoneInPlace(siteId, existing.registrationId(),
                existing.authVersion(), normalizedZone, now);
            if (updated != 1) {
                throw new IllegalStateException("Concurrent registration modification while freezing timezone");
            }
            DeviceRegistrationRow frozen = new DeviceRegistrationRow(
                existing.registrationId(), existing.siteId(), existing.protocol(), existing.deviceId(),
                existing.endpointFingerprint(), normalizedZone, existing.status(),
                existing.authVersion() + 1, existing.createdAt(), now, existing.retiredAt()
            );
            return toResolvedSource(frozen, null);
        }

        return toResolvedSource(existing, null);
    }

    /**
     * Explicitly rotates an active device registration (e.g. credential or trust rotation), retiring all active
     * child channels and minting a fresh {@code registrationId}.
     */
    @Transactional(rollbackFor = Exception.class)
    public Optional<ResolvedEventSource> rotateDeviceRegistration(String protocol, String deviceId,
                                                                  String newEndpointFingerprint, ZoneId newTimeZone) {
        String siteId = requireSiteId();
        validateProtocol(protocol);
        validateIdentifier(deviceId, "deviceId");
        String normalizedZone = normalizeTimeZone(newTimeZone);
        String now = EventUtcTimestamps.format(clock.instant());

        Optional<DeviceRegistrationRow> existingOpt = store.findActiveDevice(siteId, protocol, deviceId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        DeviceRegistrationRow existing = existingOpt.get();
        String targetFp = newEndpointFingerprint == null
            ? existing.endpointFingerprint()
            : normalizeFingerprint(newEndpointFingerprint, "newEndpointFingerprint");
        String targetZone = normalizedZone != null ? normalizedZone : existing.timeZone();
        DeviceRegistrationRow rotated = retireAndMintDevice(existing, targetFp, targetZone, now);
        return Optional.of(toResolvedSource(rotated, null));
    }

    /**
     * Marks an active device registration and all its active child channels as {@code DELETED}.
     * Historical rows are never deleted so event readback and ACL evaluation remain intact.
     */
    @Transactional(rollbackFor = Exception.class)
    public void markDeviceDeleted(String protocol, String deviceId) {
        String siteId = requireSiteId();
        validateProtocol(protocol);
        validateIdentifier(deviceId, "deviceId");
        String now = EventUtcTimestamps.format(clock.instant());

        Optional<DeviceRegistrationRow> existingOpt = store.findActiveDevice(siteId, protocol, deviceId);
        if (existingOpt.isEmpty()) {
            return;
        }
        DeviceRegistrationRow existing = existingOpt.get();
        store.transitionActiveChannelsForDevice(siteId, existing.registrationId(),
            RegistrationStatus.DELETED.name(), now, now);
        int updated = store.updateDeviceStatus(siteId, existing.registrationId(),
            RegistrationStatus.ACTIVE.name(), existing.authVersion(),
            RegistrationStatus.DELETED.name(), now, now);
        if (updated != 1) {
            throw new IllegalStateException("Concurrent registration modification while marking device deleted");
        }
    }

    /**
     * Synchronizes a channel registration under the active parent device generation.
     * Preserves {@code channelRegistrationId} when {@code channelFingerprint} is unchanged; rotates on change
     * or recreation after deletion.
     */
    @Transactional(rollbackFor = Exception.class)
    public ResolvedEventSource syncChannelRegistration(String protocol, String deviceId,
                                                       String channelId, String channelFingerprint) {
        String siteId = requireSiteId();
        validateProtocol(protocol);
        validateIdentifier(deviceId, "deviceId");
        validateIdentifier(channelId, "channelId");
        String normalizedFp = normalizeFingerprint(channelFingerprint, "channelFingerprint");
        String now = EventUtcTimestamps.format(clock.instant());

        DeviceRegistrationRow parent = store.findActiveDevice(siteId, protocol, deviceId)
            .orElseThrow(() -> new IllegalStateException(REGISTRATION_IDENTITY_UNAVAILABLE));

        Optional<ChannelRegistrationRow> existingOpt = store.findActiveChannel(siteId, parent.registrationId(), channelId);
        if (existingOpt.isEmpty()) {
            ChannelRegistrationRow created = insertActiveChannel(parent, channelId, normalizedFp, now);
            return toResolvedSource(parent, created);
        }
        ChannelRegistrationRow existing = existingOpt.get();
        if (existing.channelFingerprint().equals(normalizedFp)) {
            return toResolvedSource(parent, existing);
        }
        int retired = store.updateChannelStatus(siteId, existing.channelRegistrationId(),
            RegistrationStatus.ACTIVE.name(), existing.authVersion(),
            RegistrationStatus.RETIRED.name(), now, now);
        if (retired != 1) {
            throw new IllegalStateException("Concurrent channel registration modification while retiring");
        }
        ChannelRegistrationRow replacement = insertActiveChannel(parent, channelId, normalizedFp, now);
        return toResolvedSource(parent, replacement);
    }

    /**
     * Marks an active channel registration as {@code DELETED} while keeping the historical row.
     */
    @Transactional(rollbackFor = Exception.class)
    public void markChannelDeleted(String protocol, String deviceId, String channelId) {
        String siteId = requireSiteId();
        validateProtocol(protocol);
        validateIdentifier(deviceId, "deviceId");
        validateIdentifier(channelId, "channelId");
        String now = EventUtcTimestamps.format(clock.instant());

        Optional<DeviceRegistrationRow> parentOpt = store.findActiveDevice(siteId, protocol, deviceId);
        if (parentOpt.isEmpty()) {
            return;
        }
        Optional<ChannelRegistrationRow> existingOpt = store.findActiveChannel(siteId, parentOpt.get().registrationId(), channelId);
        if (existingOpt.isEmpty()) {
            return;
        }
        ChannelRegistrationRow existing = existingOpt.get();
        int updated = store.updateChannelStatus(siteId, existing.channelRegistrationId(),
            RegistrationStatus.ACTIVE.name(), existing.authVersion(),
            RegistrationStatus.DELETED.name(), now, now);
        if (updated != 1) {
            throw new IllegalStateException("Concurrent channel registration modification while marking deleted");
        }
    }

    /**
     * Freezes the device timezone on an active registration.
     * If unset, freezes in place and increments {@code auth_version}; if already frozen to the same zone,
     * returns unchanged; if frozen to a different zone, rotates the registration generation and retires
     * active child channels so historical events keep their original frozen timezone.
     */
    @Transactional(rollbackFor = Exception.class)
    public ResolvedEventSource freezeDeviceTimeZone(String registrationId, ZoneId zoneId) {
        String siteId = requireSiteId();
        if (!EventUtcTimestamps.isValidId32(registrationId)) {
            throw new IllegalArgumentException("registrationId must be a 32-char lowercase hex ID");
        }
        if (zoneId == null) {
            throw new IllegalArgumentException("zoneId must not be null");
        }
        String normalizedZone = normalizeTimeZone(zoneId);
        String now = EventUtcTimestamps.format(clock.instant());

        DeviceRegistrationRow existing = store.findDeviceByRegistrationId(siteId, registrationId)
            .filter(row -> RegistrationStatus.ACTIVE.name().equals(row.status()))
            .orElseThrow(() -> new IllegalStateException(REGISTRATION_IDENTITY_UNAVAILABLE));

        if (existing.timeZone() == null) {
            int updated = store.freezeDeviceTimeZoneInPlace(siteId, registrationId,
                existing.authVersion(), normalizedZone, now);
            if (updated != 1) {
                throw new IllegalStateException("Concurrent registration modification while freezing timezone");
            }
            DeviceRegistrationRow frozen = new DeviceRegistrationRow(
                existing.registrationId(), existing.siteId(), existing.protocol(), existing.deviceId(),
                existing.endpointFingerprint(), normalizedZone, existing.status(),
                existing.authVersion() + 1, existing.createdAt(), now, existing.retiredAt()
            );
            return toResolvedSource(frozen, null);
        }
        if (existing.timeZone().equals(normalizedZone)) {
            return toResolvedSource(existing, null);
        }
        DeviceRegistrationRow rotated = retireAndMintDevice(existing, existing.endpointFingerprint(), normalizedZone, now);
        return toResolvedSource(rotated, null);
    }

    // -------------------------------------------------------------------------
    // Non-breaking CRUD hooks (no-op when voglander.site-id is unset/invalid)
    // -------------------------------------------------------------------------

    @Transactional(rollbackFor = Exception.class)
    public void syncDeviceRegistrationIfConfigured(String protocol, String deviceId,
                                                   String endpointFingerprint, ZoneId initialTimeZone) {
        if (currentSiteId().isEmpty() || !isValidProtocol(protocol) || !isValidIdentifier(deviceId)) {
            return;
        }
        syncDeviceRegistration(protocol, deviceId, endpointFingerprint, initialTimeZone);
    }

    @Transactional(rollbackFor = Exception.class)
    public void rotateDeviceRegistrationIfConfigured(String protocol, String deviceId, String newEndpointFingerprint) {
        if (currentSiteId().isEmpty() || !isValidProtocol(protocol) || !isValidIdentifier(deviceId)) {
            return;
        }
        rotateDeviceRegistration(protocol, deviceId, newEndpointFingerprint, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void rotateActiveDevicesByProtocolIfConfigured(String protocol) {
        Optional<String> siteOpt = currentSiteId();
        if (siteOpt.isEmpty() || !isValidProtocol(protocol)) {
            return;
        }
        String siteId = siteOpt.get();
        String now = EventUtcTimestamps.format(clock.instant());
        List<DeviceRegistrationRow> activeDevices = store.findActiveDevicesByProtocol(siteId, protocol);
        for (DeviceRegistrationRow existing : activeDevices) {
            retireAndMintDevice(existing, existing.endpointFingerprint(), existing.timeZone(), now);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void markDeviceDeletedIfConfigured(String protocol, String deviceId) {
        if (currentSiteId().isEmpty() || !isValidProtocol(protocol) || !isValidIdentifier(deviceId)) {
            return;
        }
        markDeviceDeleted(protocol, deviceId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void syncChannelRegistrationForDeviceIfConfigured(String deviceId, String channelId, String channelFingerprint) {
        Optional<String> siteOpt = currentSiteId();
        if (siteOpt.isEmpty() || !isValidIdentifier(deviceId) || !isValidIdentifier(channelId)) {
            return;
        }
        String siteId = siteOpt.get();
        String normalizedFp = normalizeFingerprint(channelFingerprint, "channelFingerprint");
        String now = EventUtcTimestamps.format(clock.instant());
        for (DeviceRegistrationRow parent : store.findActiveDevicesByDeviceId(siteId, deviceId)) {
            Optional<ChannelRegistrationRow> existingOpt = store.findActiveChannel(siteId, parent.registrationId(), channelId);
            if (existingOpt.isEmpty()) {
                insertActiveChannel(parent, channelId, normalizedFp, now);
            } else if (!existingOpt.get().channelFingerprint().equals(normalizedFp)) {
                ChannelRegistrationRow existing = existingOpt.get();
                int retired = store.updateChannelStatus(siteId, existing.channelRegistrationId(),
                    RegistrationStatus.ACTIVE.name(), existing.authVersion(),
                    RegistrationStatus.RETIRED.name(), now, now);
                if (retired != 1) {
                    throw new IllegalStateException("Concurrent channel registration modification while retiring");
                }
                insertActiveChannel(parent, channelId, normalizedFp, now);
            }
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void markChannelDeletedForDeviceIfConfigured(String deviceId, String channelId) {
        Optional<String> siteOpt = currentSiteId();
        if (siteOpt.isEmpty() || !isValidIdentifier(deviceId) || !isValidIdentifier(channelId)) {
            return;
        }
        String siteId = siteOpt.get();
        String now = EventUtcTimestamps.format(clock.instant());
        for (DeviceRegistrationRow parent : store.findActiveDevicesByDeviceId(siteId, deviceId)) {
            Optional<ChannelRegistrationRow> existingOpt = store.findActiveChannel(siteId, parent.registrationId(), channelId);
            if (existingOpt.isPresent()) {
                ChannelRegistrationRow existing = existingOpt.get();
                int updated = store.updateChannelStatus(siteId, existing.channelRegistrationId(),
                    RegistrationStatus.ACTIVE.name(), existing.authVersion(),
                    RegistrationStatus.DELETED.name(), now, now);
                if (updated != 1) {
                    throw new IllegalStateException("Concurrent channel registration modification while marking deleted");
                }
            }
        }
    }

    public static String fingerprint(String... parts) {
        return EventUtcTimestamps.sha256Hex(parts);
    }

    // -------------------------------------------------------------------------
    // Internals
    // -------------------------------------------------------------------------

    private DeviceRegistrationRow retireAndMintDevice(DeviceRegistrationRow existing, String endpointFingerprint,
                                                      String timeZone, String now) {
        store.transitionActiveChannelsForDevice(existing.siteId(), existing.registrationId(),
            RegistrationStatus.RETIRED.name(), now, now);
        int retired = store.updateDeviceStatus(existing.siteId(), existing.registrationId(),
            RegistrationStatus.ACTIVE.name(), existing.authVersion(),
            RegistrationStatus.RETIRED.name(), now, now);
        if (retired != 1) {
            throw new IllegalStateException("Concurrent registration modification while rotating");
        }
        return insertActiveDevice(existing.siteId(), existing.protocol(), existing.deviceId(),
            endpointFingerprint, timeZone, now);
    }

    private DeviceRegistrationRow insertActiveDevice(String siteId, String protocol, String deviceId,
                                                     String endpointFingerprint, String timeZone, String now) {
        DeviceRegistrationRow row = new DeviceRegistrationRow(
            EventUtcTimestamps.newId32(), siteId, protocol, deviceId,
            endpointFingerprint, timeZone, RegistrationStatus.ACTIVE.name(),
            1L, now, now, null
        );
        if (store.insertDevice(row) != 1) {
            throw new IllegalStateException("Failed to insert device registration identity");
        }
        return row;
    }

    private ChannelRegistrationRow insertActiveChannel(DeviceRegistrationRow parent, String channelId,
                                                       String channelFingerprint, String now) {
        ChannelRegistrationRow row = new ChannelRegistrationRow(
            EventUtcTimestamps.newId32(), parent.siteId(), parent.registrationId(),
            parent.protocol(), parent.deviceId(), channelId, channelFingerprint,
            RegistrationStatus.ACTIVE.name(), 1L, now, now, null
        );
        if (store.insertChannel(row) != 1) {
            throw new IllegalStateException("Failed to insert channel registration identity");
        }
        return row;
    }

    private static ResolvedEventSource toResolvedSource(DeviceRegistrationRow device, ChannelRegistrationRow channel) {
        ZoneId zone = device.timeZone() == null ? null : ZoneId.of(device.timeZone());
        if (channel == null) {
            return new ResolvedEventSource(
                device.siteId(), device.protocol(), device.deviceId(), null,
                device.registrationId(), null, device.authVersion(), zone,
                RegistrationStatus.valueOf(device.status())
            );
        }
        RegistrationStatus deviceStatus = RegistrationStatus.valueOf(device.status());
        RegistrationStatus channelStatus = RegistrationStatus.valueOf(channel.status());
        RegistrationStatus effectiveStatus;
        if (deviceStatus == RegistrationStatus.DELETED || channelStatus == RegistrationStatus.DELETED) {
            effectiveStatus = RegistrationStatus.DELETED;
        } else if (deviceStatus == RegistrationStatus.RETIRED || channelStatus == RegistrationStatus.RETIRED) {
            effectiveStatus = RegistrationStatus.RETIRED;
        } else {
            effectiveStatus = RegistrationStatus.ACTIVE;
        }
        return new ResolvedEventSource(
            device.siteId(), device.protocol(), device.deviceId(), channel.channelId(),
            device.registrationId(), channel.channelRegistrationId(),
            effectiveAuthVersion(device, channel), zone, effectiveStatus
        );
    }

    private static long effectiveAuthVersion(DeviceRegistrationRow device, ChannelRegistrationRow channel) {
        return device.authVersion() + channel.authVersion() - 1L;
    }

    private String requireSiteId() {
        return currentSiteId().orElseThrow(() -> new IllegalStateException(REGISTRATION_IDENTITY_UNAVAILABLE));
    }

    private static boolean isValidProtocol(String protocol) {
        return PROTOCOL_GB28181.equals(protocol) || PROTOCOL_ONVIF.equals(protocol);
    }

    private static void validateProtocol(String protocol) {
        if (!isValidProtocol(protocol)) {
            throw new IllegalArgumentException("Unsupported protocol: " + protocol);
        }
    }

    private static boolean isValidIdentifier(String value) {
        return value != null && !value.isBlank()
            && value.length() <= MAX_DEVICE_OR_CHANNEL_ID_LENGTH
            && value.indexOf('\0') < 0;
    }

    private static void validateIdentifier(String value, String field) {
        if (!isValidIdentifier(value)) {
            throw new IllegalArgumentException(field + " must be 1..64 non-blank chars without NUL");
        }
    }

    private static String normalizeFingerprint(String raw, String field) {
        if (raw == null || raw.isBlank() || raw.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        if (raw.length() == 64 && isLowerHex(raw)) {
            return raw;
        }
        return EventUtcTimestamps.sha256Hex(raw);
    }

    private static boolean isLowerHex(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeTimeZone(ZoneId zoneId) {
        if (zoneId == null) {
            return null;
        }
        String id = zoneId.getId();
        if (id.isBlank() || id.length() > MAX_TIME_ZONE_LENGTH || id.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid time zone ID: " + id);
        }
        // Round-trip validation to guarantee valid IANA/offset ZoneId.
        return ZoneId.of(id).getId();
    }
}
