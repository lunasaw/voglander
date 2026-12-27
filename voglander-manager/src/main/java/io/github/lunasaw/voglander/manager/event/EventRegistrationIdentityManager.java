package io.github.lunasaw.voglander.manager.event;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationEventPublisherAware;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.client.domain.event.ActiveSubscription;
import io.github.lunasaw.voglander.client.domain.event.RegistrationStatus;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionWrite;
import io.github.lunasaw.voglander.client.service.event.EventSourceRegistry;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.repository.event.EventSubscriptionLeaseStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore.ChannelRegistrationRow;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore.DeviceRegistrationRow;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore.GbVersion;
import lombok.extern.slf4j.Slf4j;

/**
 * Manages generational device and channel registration identities and frozen device timezones.
 * Implements {@link EventSourceRegistry} with strict fail-closed semantics when {@code voglander.site-id}
 * is unset or invalid.
 */
@Slf4j
@Component
public class EventRegistrationIdentityManager implements EventSourceRegistry, ApplicationEventPublisherAware {

    public static final String PROTOCOL_GB28181 = "GB28181";
    public static final String PROTOCOL_ONVIF = "ONVIF";
    public static final String REGISTRATION_IDENTITY_UNAVAILABLE = "REGISTRATION_IDENTITY_UNAVAILABLE";

    private static final int MAX_DEVICE_OR_CHANNEL_ID_LENGTH = 64;
    private static final int MAX_TIME_ZONE_LENGTH = 64;

    private final EventRegistrationIdentityStore store;
    private final EventPlatformProperties properties;
    private final Clock clock;
    private final EventSubscriptionLeaseStore subscriptions;
    private final String instanceId = EventUtcTimestamps.newId32();
    private ApplicationEventPublisher publisher;

    @Override
    public void setApplicationEventPublisher(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    @Autowired
    public EventRegistrationIdentityManager(EventRegistrationIdentityStore store,
                                            EventPlatformProperties properties,
                                            EventSubscriptionLeaseStore subscriptions) {
        this(store, properties, Clock.systemUTC(), subscriptions);
    }

    public EventRegistrationIdentityManager(EventRegistrationIdentityStore store,
                                            EventPlatformProperties properties) {
        this(store, properties, Clock.systemUTC());
    }

    public EventRegistrationIdentityManager(EventRegistrationIdentityStore store,
                                            EventPlatformProperties properties,
                                            Clock clock) {
        this(store, properties, clock, null);
    }

    public EventRegistrationIdentityManager(EventRegistrationIdentityStore store,
                                            EventPlatformProperties properties, Clock clock,
                                            EventSubscriptionLeaseStore subscriptions) {
        this.subscriptions = subscriptions;
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public Optional<String> currentSiteId() {
        return properties.deploymentSite(store::isSiteCompatible);
    }

    public Optional<EventRegistrationSnapshot> currentSnapshot(String protocol, String deviceId) {
        return currentSnapshotAt(protocol, deviceId, null);
    }

    // A mutation timestamp is sampled before COMMIT. Keep the first positive observation
    // of each immutable generation in this JVM, shared by the maintenance and ingress readers.
    // No cached value replaces the live database checks. Eviction only requires a new REGISTER.
    private static final int MAX_GB_VERSIONS = 65536;
    private static final LinkedHashMap<GbVersion, Instant> GB_VISIBLE = new LinkedHashMap<>(256, 0.75f, true);

    private static synchronized Instant observed(GbVersion version, Instant at) {
        Instant first = GB_VISIBLE.get(version);
        if (first == null && at != null) {
            if (GB_VISIBLE.size() >= MAX_GB_VERSIONS) {
                GB_VISIBLE.remove(GB_VISIBLE.keySet().iterator().next());
            }
            GB_VISIBLE.put(version, at);
            first = at;
        }
        return first;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void observeCommittedGbInventory() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        try {
            currentSiteId().ifPresent(site -> store.visitActiveGbVersions(site, v -> observed(v, clock.instant())));
        } catch (RuntimeException ex) {
            log.warn("GB registration visibility unavailable, type={}", ex.getClass().getSimpleName());
        }
    }

    private void committedVersion(String protocol, GbVersion version) {
        if (!PROTOCOL_GB28181.equals(protocol)) {
            return;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            observed(version, clock.instant());
        } else if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                private boolean discarded;

                @Override
                public void savepointRollback(Object savepoint) {
                    discarded = true;
                }

                @Override
                public void afterCommit() {
                    if (!discarded) {
                        observed(version, clock.instant());
                    }
                }
            });
        }
    }

    private boolean visibleBefore(DeviceRegistrationRow parent, List<EventRegistrationIdentityStore.BindingRow> rows,
                                  Instant receivedAt) {
        // Only a committed read can teach this node about changes made by another process.
        Instant readAt = TransactionSynchronizationManager.isActualTransactionActive() ? null : clock.instant();
        Instant known = observed(new GbVersion(parent.siteId(), parent.registrationId(), null, parent.authVersion()), readAt);
        boolean ready = known != null && known.isBefore(receivedAt);
        for (var row : rows) {
            var child = row.channel();
            if (child != null) {
                known = observed(new GbVersion(parent.siteId(), parent.registrationId(),
                    child.channelRegistrationId(), child.authVersion()), readAt);
                ready &= known != null && known.isBefore(receivedAt);
            }
        }
        return ready;
    }

    /**
     * Only attest identities already known when the peer registered. A delayed REGISTER cannot
     * bind an identity installed while the callback waited. Equal timestamps are not ordered.
     */
    public Optional<EventRegistrationSnapshot> currentSnapshotAt(String protocol, String deviceId, Instant registeredAt) {
        Optional<String> site = currentSiteId();
        if (site.isEmpty() || !isValidProtocol(protocol) || !isValidIdentifier(deviceId)) {
            return Optional.empty();
        }
        var rows = store.currentBindings(site.get(), protocol, deviceId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        DeviceRegistrationRow parent = rows.get(0).device();
        if (!parent.deviceId().equals(deviceId) || !parent.protocol().equals(protocol)
                || !parent.siteId().equals(site.get()) || rows.stream().anyMatch(row -> !row.device().equals(parent))) {
            return Optional.empty();
        }
        if (registeredAt != null) {
            String cutoff = EventUtcTimestamps.format(registeredAt);
            if (PROTOCOL_GB28181.equals(protocol) && !visibleBefore(parent, rows, registeredAt)
                    || parent.updatedAt().compareTo(cutoff) >= 0 || rows.stream().anyMatch(row ->
                    row.channel() != null && row.channel().updatedAt().compareTo(cutoff) >= 0)) {
                return Optional.empty();
            }
        }
        return Optional.of(new EventRegistrationSnapshot(toResolvedSource(parent, null),
            rows.stream().filter(row -> row.channel() != null)
                .map(row -> toResolvedSource(parent, row.channel())).toList()));
    }

    /** A matching camera row alone cannot vouch for a registration skipped while the site was disabled. */
    public boolean matchesOnvifEndpoint(String deviceId, String registrationId, long authVersion,
                                        String node, String endpoint) {
        if (!isValidIdentifier(deviceId) || !EventUtcTimestamps.isValidId32(registrationId)
                || node == null || node.isBlank() || endpoint == null || endpoint.isBlank()) {
            return false;
        }
        return currentSiteId().flatMap(site -> store.findActiveDevice(site, PROTOCOL_ONVIF, deviceId))
            .filter(row -> registrationId.equals(row.registrationId()) && row.authVersion() == authVersion
                && fingerprint(PROTOCOL_ONVIF, node, endpoint).equals(row.endpointFingerprint())).isPresent();
    }

    @Override
    public Optional<ActiveSubscription> currentSubscription(String sourceId) {
        if (subscriptions == null || !EventUtcTimestamps.isValidId32(sourceId)) {
            return Optional.empty();
        }
        return currentSiteId().flatMap(site -> subscriptions.activeForSource(site, sourceId));
    }

    String subscriptionInstanceId() {
        return instanceId;
    }

    @Override
    public Optional<SubscriptionWrite.Window> authorizeSubscription(SubscriptionWrite write) {
        if (subscriptions == null || write == null || write.permit() == null || write.source() == null
                || write.lookup() == null || write.lookup().fingerprint() == null
                || !write.lookup().fingerprint().matches("[a-f0-9]{64}")
                || !TransactionSynchronizationManager.isActualTransactionActive()) {
            return Optional.empty();
        }
        SubscriptionPermit expected = write.permit();
        ResolvedEventSource source = write.source();
        if (!expected.holderNodeId().equals(instanceId) || !PROTOCOL_ONVIF.equals(source.protocol())
                || !expected.registrationId().equals(source.registrationId()) || !expected.siteId().equals(source.siteId())
                || !expected.deviceId().equals(source.deviceId())) {
            return Optional.empty();
        }
        boolean recovery = expected.state() == SubscriptionPermit.State.GAPPING;
        if (recovery) {
            if (write.gapReason() != expected.gapReason() || !(write.lookup() instanceof SubscriptionWrite.StoredSource)) {
                return Optional.empty();
            }
        } else {
            if (expected.state() != SubscriptionPermit.State.ACTIVE || source.status() != RegistrationStatus.ACTIVE
                    || !supports(expected, write.topicLocalPath())
                    || write.gapReason() != null && (write.gapReason() != DeviceEventGapReasonEnum.DELETED
                        || !(write.lookup() instanceof SubscriptionWrite.StoredSource))) {
                return Optional.empty();
            }
        }
        // The writer has taken the source and registration locks. Check the pinned parent version separately
        // since a channel's effective authVersion combines both generations.
        var parent = store.lockDevice(source.siteId(), source.registrationId());
        if (parent.isEmpty() || !parent.get().deviceId().equals(source.deviceId())
                || !PROTOCOL_ONVIF.equals(parent.get().protocol())
                || !recovery && (!"ACTIVE".equals(parent.get().status())
                    || parent.get().authVersion() != expected.authVersion())) {
            return Optional.empty();
        }
        if (write.lookup() instanceof SubscriptionWrite.StoredSource lookup
                && (!EventUtcTimestamps.isValidId32(lookup.sourceId()) || !subscriptions.matches(source, lookup))) {
            return Optional.empty();
        }
        return subscriptions.lock(source.siteId(), source.registrationId()).filter(expected::equals)
            .map(row -> new SubscriptionWrite.Window(row.epoch(), subscriptions.databaseNow(), row.expiresAt()));
    }

    @Override
    public boolean rotateAfterDeletion(SubscriptionPermit permit) {
        if (permit == null || subscriptions == null || permit.state() != SubscriptionPermit.State.ACTIVE
                || !TransactionSynchronizationManager.isActualTransactionActive() || !instanceId.equals(permit.holderNodeId())) {
            return false;
        }
        Instant now = subscriptions.databaseNow();
        return permit.currentAt(now) && subscriptions.replace(permit, permit.afterDeletion(), now);
    }

    private static boolean supports(SubscriptionPermit lease, String topic) {
        return DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION.equals(topic) && (lease.topicMask() & 1) != 0
            || DeviceEventCanonicalCodec.ONVIF_TOPIC_VIDEO_SOURCE_MOTION.equals(topic) && (lease.topicMask() & 2) != 0;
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
        return resolve(deviceId, channelId, registrationId, channelRegistrationId, false);
    }

    /** Called inside the writer's transaction, including when no source row exists yet. */
    @Override
    public Optional<ResolvedEventSource> resolveEventSourceForUpdate(String deviceId, String channelId,
                                                                    String registrationId, String channelRegistrationId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Registration locking requires a write transaction");
        }
        return resolve(deviceId, channelId, registrationId, channelRegistrationId, true);
    }

    private Optional<ResolvedEventSource> resolve(String deviceId, String channelId, String registrationId,
                                                  String channelRegistrationId, boolean lock) {
        Optional<String> siteOpt = currentSiteId();
        if (siteOpt.isEmpty() || !isValidIdentifier(deviceId) || !EventUtcTimestamps.isValidId32(registrationId)) {
            return Optional.empty();
        }
        if ((channelId == null) != (channelRegistrationId == null)) {
            return Optional.empty();
        }
        String siteId = siteOpt.get();
        Optional<DeviceRegistrationRow> deviceOpt = lock ? store.lockDevice(siteId, registrationId)
            : store.findDeviceByRegistrationId(siteId, registrationId);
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
        Optional<ChannelRegistrationRow> channelOpt = lock ? store.lockChannel(siteId, registrationId, channelRegistrationId)
            : store.findChannelByRegistrationId(siteId, channelRegistrationId);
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
        // Existing callers of this low-level API attest that the same asset moved to another endpoint.
        return syncDevice(protocol, deviceId, endpointFingerprint, initialTimeZone, true);
    }

    private ResolvedEventSource syncDevice(String protocol, String deviceId, String endpointFingerprint,
                                           ZoneId initialTimeZone, boolean sameAsset) {
        String siteId = requireSiteId();
        validateProtocol(protocol);
        validateIdentifier(deviceId, "deviceId");
        String normalizedFp = normalizeFingerprint(endpointFingerprint, "endpointFingerprint");
        String normalizedZone = normalizeTimeZone(initialTimeZone);
        String now = EventUtcTimestamps.format(clock.instant());

        Optional<DeviceRegistrationRow> existingOpt = store.lockActiveDevice(siteId, protocol, deviceId);
        if (existingOpt.isEmpty()) {
            DeviceRegistrationRow created = insertActiveDevice(siteId, protocol, deviceId, normalizedFp, normalizedZone, now);
            changed(created, null);
            return toResolvedSource(created, null);
        }

        DeviceRegistrationRow existing = existingOpt.get();
        boolean fingerprintChanged = !existing.endpointFingerprint().equals(normalizedFp);
        boolean frozenZoneChanged = normalizedZone != null
            && existing.timeZone() != null
            && !existing.timeZone().equals(normalizedZone);

        if (fingerprintChanged || frozenZoneChanged) {
            String targetZone = normalizedZone == null && sameAsset ? existing.timeZone() : normalizedZone;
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
            committedVersion(frozen.protocol(), new GbVersion(siteId, frozen.registrationId(), null, frozen.authVersion()));
            changed(existing, null);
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

        Optional<DeviceRegistrationRow> existingOpt = store.lockActiveDevice(siteId, protocol, deviceId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        DeviceRegistrationRow existing = existingOpt.get();
        String targetFp = newEndpointFingerprint == null
            ? existing.endpointFingerprint()
            : normalizeFingerprint(newEndpointFingerprint, "newEndpointFingerprint");
        // An explicit physical replacement cannot inherit the previous camera's time zone.
        DeviceRegistrationRow rotated = retireAndMintDevice(existing, targetFp, normalizedZone, now);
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

        Optional<DeviceRegistrationRow> existingOpt = store.lockActiveDevice(siteId, protocol, deviceId);
        if (existingOpt.isEmpty()) {
            return;
        }
        DeviceRegistrationRow existing = existingOpt.get();
        transitionDevice(existing, RegistrationStatus.DELETED, now);
        changed(existing, null);
    }

    /** The maintenance transaction may only insert missing rows, even if another writer wins after preflight. */
    void addMissingGbRegistrations(String deviceId, String expectedParent, String fingerprint, List<String> missing) {
        EventMaintenance.require(TransactionSynchronizationManager.isActualTransactionActive(), "TRANSACTION_REQUIRED");
        String siteId = requireSiteId();
        validateIdentifier(deviceId, "deviceId");
        String endpoint = normalizeFingerprint(fingerprint, "endpointFingerprint");
        String now = EventUtcTimestamps.format(clock.instant());
        var current = store.lockActiveDevice(siteId, PROTOCOL_GB28181, deviceId);
        EventMaintenance.require(Objects.equals(current.map(DeviceRegistrationRow::registrationId).orElse(null), expectedParent),
            "PREVIEW_CHANGED");
        DeviceRegistrationRow parent;
        if (current.isEmpty()) {
            parent = insertActiveDevice(siteId, PROTOCOL_GB28181, deviceId, endpoint, null, now);
            changed(parent, null);
        } else {
            parent = current.get();
            EventMaintenance.require(endpoint.equals(parent.endpointFingerprint()), "ENDPOINT_CONFLICT");
        }
        for (String channelId : missing) {
            validateIdentifier(channelId, "channelId");
            var existing = store.lockActiveChannel(siteId, parent.registrationId(), channelId);
            EventMaintenance.require(existing.isEmpty(), "CHANNEL_CONFLICT");
            ChannelRegistrationRow child = insertActiveChannel(parent, channelId,
                EventAssetIdentity.channelFingerprint(deviceId, channelId), now);
            changed(parent, child);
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

        DeviceRegistrationRow parent = store.lockActiveDevice(siteId, protocol, deviceId)
            .orElseThrow(() -> new IllegalStateException(REGISTRATION_IDENTITY_UNAVAILABLE));

        Optional<ChannelRegistrationRow> existing = store.lockActiveChannel(siteId, parent.registrationId(), channelId);
        ChannelRegistrationRow channel = syncChannelUnderParent(parent, channelId, normalizedFp, now, existing);
        return toResolvedSource(parent, channel);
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

        Optional<DeviceRegistrationRow> parentOpt = store.lockActiveDevice(siteId, protocol, deviceId);
        if (parentOpt.isEmpty()) {
            return;
        }
        Optional<ChannelRegistrationRow> existingOpt = store.lockActiveChannel(siteId, parentOpt.get().registrationId(), channelId);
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
        changed(parentOpt.get(), existing);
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

        DeviceRegistrationRow existing = store.lockDevice(siteId, registrationId)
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
            committedVersion(frozen.protocol(), new GbVersion(siteId, frozen.registrationId(), null, frozen.authVersion()));
            changed(existing, null);
            return toResolvedSource(frozen, null);
        }
        if (existing.timeZone().equals(normalizedZone)) {
            return toResolvedSource(existing, null);
        }
        DeviceRegistrationRow rotated = retireAndMintDevice(existing, existing.endpointFingerprint(), normalizedZone, now);
        return toResolvedSource(rotated, null);
    }

    // -------------------------------------------------------------------------
    // CRUD hooks. Without a usable site, a proven identity change can only revoke existing generations.
    // -------------------------------------------------------------------------

    @Transactional(rollbackFor = Exception.class)
    public void syncDeviceRegistrationIfConfigured(String protocol, String deviceId,
                                                   String endpointFingerprint, ZoneId initialTimeZone) {
        if (currentSiteId().isEmpty() || !isValidProtocol(protocol) || !isValidIdentifier(deviceId)) {
            return;
        }
        // CRUD and protocol callbacks cannot attest a changed camera's time zone.
        syncDevice(protocol, deviceId, endpointFingerprint, initialTimeZone, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public void rotateDeviceRegistrationIfConfigured(String protocol, String deviceId, String newEndpointFingerprint) {
        if (!isValidProtocol(protocol) || !isValidIdentifier(deviceId)) {
            return;
        }
        if (currentSiteId().isEmpty()) {
            invalidateWithoutSite(protocol, deviceId, RegistrationStatus.RETIRED);
            return;
        }
        rotateDeviceRegistration(protocol, deviceId, newEndpointFingerprint, null);
    }

    /** A stale trust record at the former endpoint cannot speak for the camera's new generation. */
    @Transactional(rollbackFor = Exception.class)
    public void rotateOnvifCredentialBinding(String deviceId, String node, String endpoint) {
        if (!isValidIdentifier(deviceId)) {
            return;
        }
        var site = currentSiteId();
        String expected = fingerprint(PROTOCOL_ONVIF, node, endpoint);
        var candidates = site.map(id -> store.lockActiveDevice(id, PROTOCOL_ONVIF, deviceId).stream().toList())
            .orElseGet(() -> store.lockActiveDevicesForInvalidation(deviceId));
        String now = EventUtcTimestamps.format(clock.instant());
        for (var existing : candidates) {
            if (!PROTOCOL_ONVIF.equals(existing.protocol()) || !deviceId.equals(existing.deviceId())
                    || !expected.equals(existing.endpointFingerprint())) {
                continue;
            }
            if (site.isPresent()) {
                // A credential change alone does not change the verified camera's time zone.
                retireAndMintDevice(existing, expected, existing.timeZone(), now);
            } else {
                transitionDevice(existing, RegistrationStatus.RETIRED, now);
                changed(existing, null);
            }
        }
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
        if (!isValidProtocol(protocol) || !isValidIdentifier(deviceId)) {
            return;
        }
        if (currentSiteId().isEmpty()) {
            invalidateWithoutSite(protocol, deviceId, RegistrationStatus.DELETED);
            return;
        }
        markDeviceDeleted(protocol, deviceId);
    }

    private void invalidateWithoutSite(String protocol, String deviceId, RegistrationStatus status) {
        String now = EventUtcTimestamps.format(clock.instant());
        for (DeviceRegistrationRow existing : store.lockActiveDevicesForInvalidation(deviceId, protocol)) {
            if (protocol.equals(existing.protocol())) {
                transitionDevice(existing, status, now);
                changed(existing, null);
            }
        }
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
        List<DeviceRegistrationRow> parents = store.lockActiveDevicesByDeviceId(siteId, deviceId);
        if (parents.size() != 1) {
            log.warn("Event channel registration skipped: unresolved parent count={}", parents.size());
            return;
        }
        DeviceRegistrationRow parent = parents.get(0);
        Optional<ChannelRegistrationRow> existing = store.lockActiveChannel(siteId, parent.registrationId(), channelId);
        if (existing.isEmpty() && store.hasPreviousOwner(siteId, parent.registrationId(), deviceId, channelId)) {
            // A cached catalog row is not proof that the new generation owns a channel with the old number.
            log.warn("Event channel registration skipped: ownership confirmation required");
            return;
        }
        syncChannelUnderParent(parent, channelId, normalizedFp, now, existing);
    }

    @Transactional(rollbackFor = Exception.class)
    public void markChannelDeletedForDeviceIfConfigured(String deviceId, String channelId) {
        if (!isValidIdentifier(deviceId) || !isValidIdentifier(channelId)) {
            return;
        }
        String now = EventUtcTimestamps.format(clock.instant());
        var parents = currentSiteId().map(site -> store.lockActiveDevicesByDeviceId(site, deviceId))
            .orElseGet(() -> store.lockActiveDevicesForInvalidation(deviceId));
        for (DeviceRegistrationRow parent : parents) {
            String siteId = parent.siteId();
            Optional<ChannelRegistrationRow> existingOpt = store.lockActiveChannel(siteId, parent.registrationId(), channelId)
                .filter(row -> deviceId.equals(row.deviceId()) && channelId.equals(row.channelId()));
            if (existingOpt.isPresent()) {
                ChannelRegistrationRow existing = existingOpt.get();
                int updated = store.updateChannelStatus(siteId, existing.channelRegistrationId(),
                    RegistrationStatus.ACTIVE.name(), existing.authVersion(),
                    RegistrationStatus.DELETED.name(), now, now);
                if (updated != 1) {
                    throw new IllegalStateException("Concurrent channel registration modification while marking deleted");
                }
                changed(parent, existing);
            }
        }
    }

    public static String fingerprint(String... parts) {
        return EventUtcTimestamps.sha256Hex(parts);
    }

    // -------------------------------------------------------------------------
    // Internals
    // -------------------------------------------------------------------------

    private ChannelRegistrationRow syncChannelUnderParent(DeviceRegistrationRow parent, String channelId,
                                                          String normalizedFp, String now,
                                                          Optional<ChannelRegistrationRow> existingOpt) {
        if (existingOpt.isEmpty()) {
            ChannelRegistrationRow created = insertActiveChannel(parent, channelId, normalizedFp, now);
            changed(parent, created);
            return created;
        }
        ChannelRegistrationRow existing = existingOpt.get();
        if (existing.channelFingerprint().equals(normalizedFp)) {
            return existing;
        }
        return replaceChannel(parent, existing, normalizedFp, now);
    }

    /** Explicit same-number replacement. Never change the fingerprint to manufacture a rotation. */
    ResolvedEventSource rotateChannel(ResolvedEventSource expected, String fingerprint) {
        String site = requireSiteId();
        DeviceRegistrationRow parent = store.lockDevice(site, expected.registrationId()).orElseThrow();
        ChannelRegistrationRow existing = store.lockChannel(site, parent.registrationId(),
            expected.channelRegistrationId()).orElseThrow();
        if (expected.status() != RegistrationStatus.ACTIVE || !expected.equals(toResolvedSource(parent, existing))) {
            throw new IllegalStateException(REGISTRATION_IDENTITY_UNAVAILABLE);
        }
        ChannelRegistrationRow current = replaceChannel(parent, existing,
            normalizeFingerprint(fingerprint, "channelFingerprint"), EventUtcTimestamps.format(clock.instant()));
        return toResolvedSource(parent, current);
    }

    private ChannelRegistrationRow replaceChannel(DeviceRegistrationRow parent, ChannelRegistrationRow existing,
                                                   String normalizedFp, String now) {
        int retired = store.updateChannelStatus(parent.siteId(), existing.channelRegistrationId(),
            RegistrationStatus.ACTIVE.name(), existing.authVersion(),
            RegistrationStatus.RETIRED.name(), now, now);
        if (retired != 1) {
            throw new IllegalStateException("Concurrent channel registration modification while retiring");
        }
        ChannelRegistrationRow created = insertActiveChannel(parent, existing.channelId(), normalizedFp, now);
        changed(parent, existing);
        return created;
    }

    private void transitionDevice(DeviceRegistrationRow existing, RegistrationStatus status, String now) {
        int updated = store.updateDeviceStatus(existing.siteId(), existing.registrationId(),
            RegistrationStatus.ACTIVE.name(), existing.authVersion(), status.name(), now, now);
        if (updated != 1) {
            throw new IllegalStateException("Concurrent registration modification while invalidating device");
        }
        store.transitionActiveChannelsForDevice(existing.siteId(), existing.registrationId(), status.name(), now, now);
    }

    private DeviceRegistrationRow retireAndMintDevice(DeviceRegistrationRow existing, String endpointFingerprint,
                                                      String timeZone, String now) {
        transitionDevice(existing, RegistrationStatus.RETIRED, now);
        DeviceRegistrationRow current = insertActiveDevice(existing.siteId(), existing.protocol(), existing.deviceId(),
            endpointFingerprint, timeZone, now);
        changed(existing, null);
        return current;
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
        committedVersion(protocol, new GbVersion(siteId, row.registrationId(), null, row.authVersion()));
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
        committedVersion(row.protocol(), new GbVersion(row.siteId(), row.registrationId(), row.channelRegistrationId(), row.authVersion()));
        return row;
    }

    private void changed(DeviceRegistrationRow device, ChannelRegistrationRow channel) {
        if (publisher == null) {
            return;
        }
        EventRegistrationChanged change = new EventRegistrationChanged(device.siteId(), device.protocol(),
            device.deviceId(), device.registrationId(), channel == null ? null : channel.channelId(),
            channel == null ? null : channel.channelRegistrationId());
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            publishInvalidation(change);
            return;
        }
        var pending = TransactionSynchronizationManager.getSynchronizations().stream()
            .filter(PendingChanges.class::isInstance).map(PendingChanges.class::cast)
            .filter(queue -> queue.owner == this).findFirst().orElseGet(() -> {
                PendingChanges created = new PendingChanges(this);
                TransactionSynchronizationManager.registerSynchronization(created);
                return created;
            });
        pending.events.add(change);
    }

    /** A failed savepoint must not discard earlier successful changes or publish the failed item. */
    private static final class PendingChanges implements TransactionSynchronization {
        private final EventRegistrationIdentityManager owner;
        private final List<EventRegistrationChanged> events = new ArrayList<>();
        private final IdentityHashMap<Object, Integer> sizes = new IdentityHashMap<>();

        private PendingChanges(EventRegistrationIdentityManager owner) {
            this.owner = owner;
        }

        @Override
        public void savepoint(Object savepoint) {
            sizes.put(savepoint, events.size());
        }

        @Override
        public void savepointRollback(Object savepoint) {
            int kept = sizes.getOrDefault(savepoint, 0);
            events.subList(Math.min(kept, events.size()), events.size()).clear();
        }

        @Override
        public void afterCommit() {
            events.forEach(owner::publishInvalidation);
        }
    }

    private void publishInvalidation(EventRegistrationChanged change) {
        try {
            publisher.publishEvent(change);
        } catch (RuntimeException ex) {
            // A local cache miss cannot reverse committed data. Writers always re-check the exact generation.
            log.warn("Event registration binding invalidation failed, type={}", ex.getClass().getSimpleName());
        }
    }

    static ResolvedEventSource toResolvedSource(DeviceRegistrationRow device, ChannelRegistrationRow channel) {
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
        String id = ZoneOffset.UTC.equals(zoneId) ? "UTC" : zoneId.getId();
        if (id.isBlank() || id.length() > MAX_TIME_ZONE_LENGTH || id.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid time zone ID: " + id);
        }
        if (!ZoneId.getAvailableZoneIds().contains(id)) {
            throw new IllegalArgumentException("An IANA time zone is required");
        }
        return id;
    }
}
