package io.github.lunasaw.voglander.manager.event;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignalGapControl;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.RegistrationStatus;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit.State;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventSubscriptionLeaseStore;

/**
 * One holder per registered ONVIF device. No external I/O occurs while database locks are held.
 * The only durable cleanup cursor is a LIVE source. Processing and advancing that source is atomic.
 */
@Component
public class OnvifSubscriptionManager {
    private static final int MAX_BATCH = 256;
    private static final Duration MAX_TTL = Duration.ofMinutes(10);

    private final DeviceEventStore events;
    private final EventSubscriptionLeaseStore leases;
    private final EventRegistrationIdentityManager registry;
    private final DeviceEventManager writer;

    public OnvifSubscriptionManager(DeviceEventStore events, EventSubscriptionLeaseStore leases,
                                    EventRegistrationIdentityManager registry, DeviceEventManager writer) {
        this.events = events;
        this.leases = leases;
        this.registry = registry;
        this.writer = writer;
    }

    /** Read the observation generation for the next notification. The writer rechecks under lock. */
    public record Position(long captureEpoch, boolean gap, String sequenceScope, String sequence, String orderAt,
                           long stateVersion) {}

    public Position position(SubscriptionPermit token, String fingerprint) {
        if (!local(token) || token.state() != State.ACTIVE || fingerprint == null || !fingerprint.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Observation lookup requires exact identity");
        }
        var existing = events.findSourceByFingerprint(token.siteId(), fingerprint);
        if (existing.isEmpty()) {
            return new Position(1, false, null, null, null, 0);
        }
        var row = existing.get();
        if (!token.registrationId().equals(row.registrationId()) || !token.deviceId().equals(row.deviceId())
                || !"ONVIF".equals(row.protocol())) {
            throw new IllegalStateException("Observation registration mismatch");
        }
        return new Position(row.captureEpoch(), "GAP".equals(row.continuity()), row.sequenceScope(),
            row.lastSequence(), row.lastOrderAt(), row.stateVersion());
    }

    public record Claim(Optional<SubscriptionPermit> permit, boolean configurationMismatch) {
        private static final Claim INVALID = new Claim(Optional.empty(), true);
        private static final Claim STANDBY = new Claim(Optional.empty(), false);
    }

    public Optional<SubscriptionPermit> claim(ResolvedEventSource device, String policy, Duration ttl) {
        return claimForCollection(device, policy, ttl).permit();
    }

    public Claim claimForCollection(ResolvedEventSource device, String policy, Duration ttl) {
        if (device == null || !"ONVIF".equals(device.protocol()) || device.channelId() != null
                || device.status() != RegistrationStatus.ACTIVE || policy == null
                || !policy.matches("[0-9a-f]{64}") || !valid(ttl)) {
            return Claim.INVALID;
        }
        return updateLease(Claim.STANDBY, () -> {
            if (registry.resolveEventSourceForUpdate(device.deviceId(), null, device.registrationId(), null)
                    .filter(device::equals).isEmpty()) {
                return Claim.INVALID;
            }
            var old = leases.lock(device.siteId(), device.registrationId()).orElse(null);
            Instant now = leases.databaseNow();
            if (old != null) {
                if (!old.policyDigest().equals(policy) || !old.deviceId().equals(device.deviceId())) {
                    return Claim.INVALID;
                }
                if (old.currentAt(now)) {
                    return Claim.STANDBY;
                }
            }
            return new Claim(fence(device, old, policy, now, ttl), false);
        });
    }

    private Optional<SubscriptionPermit> fence(ResolvedEventSource device, SubscriptionPermit old,
                                               String policy, Instant now, Duration ttl) {
        var next = new SubscriptionPermit(device.siteId(), device.registrationId(), device.deviceId(),
            registry.subscriptionInstanceId(), old == null ? 1 : Math.incrementExact(old.generation()),
            old == null ? 1 : Math.incrementExact(old.version()), device.authVersion(), now.plus(ttl),
            State.GAPPING, 0, policy, old != null && old.state() == State.GAPPING
                ? old.gapReason() : DeviceEventGapReasonEnum.SUBSCRIPTION_LOST);
        boolean stored = old == null ? leases.insert(next, now) : leases.replace(old, next, now);
        // Acquisition fences an expired or released predecessor. Only the new lease must still be valid.
        return stored ? confirmAtCommit(next, next.expiresAt()) : Optional.empty();
    }

    public Optional<SubscriptionPermit> activate(SubscriptionPermit token, int topics, Duration ttl) {
        if (token == null || token.state() != State.STARTING || topics < 1 || topics > 3 || !valid(ttl)) {
            return Optional.empty();
        }
        return transition(token, State.ACTIVE, topics, null, ttl);
    }

    public Optional<SubscriptionPermit> renew(SubscriptionPermit token, Duration ttl) {
        if (token == null || token.state() != State.ACTIVE || !valid(ttl)) {
            return Optional.empty();
        }
        return transition(token, State.ACTIVE, token.topicMask(), null, ttl);
    }

    public Optional<SubscriptionPermit> interrupt(SubscriptionPermit token, DeviceEventGapReasonEnum reason) {
        if (token == null || (token.state() != State.ACTIVE && token.state() != State.STARTING)
                || reason == null || reason == DeviceEventGapReasonEnum.DELETED) {
            return Optional.empty();
        }
        return transition(token, State.GAPPING, 0, reason, null);
    }

    /** An old holder cannot clear a new one even when a SOAP call finishes after revocation. */
    public boolean current(SubscriptionPermit token) {
        if (!local(token)) {
            return false;
        }
        return events.executeInNewWriteTransaction(() -> owns(token, true) && token.currentAt(leases.databaseNow()));
    }

    private boolean local(SubscriptionPermit token) {
        return token != null && token.state() != State.RELEASED
            && registry.subscriptionInstanceId().equals(token.holderNodeId());
    }

    private boolean owns(SubscriptionPermit token, boolean requireActive) {
        var registered = registry.resolveEventSourceForUpdate(token.deviceId(), null, token.registrationId(), null);
        if (registered.isEmpty() || !registered.get().siteId().equals(token.siteId())
                || !"ONVIF".equals(registered.get().protocol())
                || requireActive && (registered.get().status() != RegistrationStatus.ACTIVE
                    || registered.get().authVersion() != token.authVersion())) {
            return false;
        }
        return leases.lock(token.siteId(), token.registrationId()).filter(token::equals).isPresent();
    }

    private Optional<SubscriptionPermit> transition(SubscriptionPermit token, State state, int topics,
                                                   DeviceEventGapReasonEnum reason, Duration ttl) {
        if (!local(token)) {
            return Optional.empty();
        }
        return updateLease(Optional.empty(), () -> {
            if (!owns(token, state == State.ACTIVE || state == State.STARTING)) {
                return Optional.empty();
            }
            boolean pending = token.state() == State.GAPPING && leases.outstanding(token).isPresent();
            Instant now = leases.databaseNow();
            if (!token.currentAt(now)) {
                return Optional.empty();
            }
            if (pending) {
                return confirmAtCommit(token, token.expiresAt());
            }
            Instant until = state == State.RELEASED ? now : ttl == null ? token.expiresAt() : now.plus(ttl);
            var next = new SubscriptionPermit(token.siteId(), token.registrationId(), token.deviceId(),
                token.holderNodeId(), token.generation(), Math.incrementExact(token.version()), token.authVersion(),
                until, state, topics, token.policyDigest(), reason);
            if (!leases.replace(token, next, now)) {
                return Optional.empty();
            }
            // Renewing cannot outlive the old right to write. A shorter replacement must also be usable.
            Instant deadline = state != State.RELEASED && until.isBefore(token.expiresAt()) ? until : token.expiresAt();
            return confirmAtCommit(next, deadline);
        });
    }

    private static final class LeaseExpiredException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private <T> T updateLease(T expired, Supplier<T> update) {
        try {
            return events.executeInNewWriteTransaction(update);
        } catch (LeaseExpiredException ex) {
            return expired;
        }
    }

    private Optional<SubscriptionPermit> confirmAtCommit(SubscriptionPermit token, Instant deadline) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                if (!leases.databaseNow().isBefore(deadline)) {
                    throw new LeaseExpiredException();
                }
            }
        });
        return Optional.of(token);
    }

    /**
     * Drain at most budget sources, without holding a lease lock across transactions. Each gap obtains
     * the source first, then the parent and optional child, and finally checks the exact fenced lease.
     * A holder that dies between sources leaves only the remaining LIVE rows for its successor.
     */
    public Optional<SubscriptionPermit> advance(SubscriptionPermit token, int budget, boolean start) {
        if (!local(token) || token.state() != State.GAPPING || budget < 1 || budget > MAX_BATCH) {
            return Optional.empty();
        }
        for (int i = 0; i < budget; i++) {
            Optional<String> id = leases.outstanding(token);
            if (id.isEmpty()) {
                break;
            }
            var row = events.findSourceById(id.get()).orElseThrow();
            var source = registry.resolveEventSource(row.deviceId(), row.channelId(), row.registrationId(),
                row.channelRegistrationId());
            if (source.isEmpty() || !token.currentAt(leases.databaseNow())) {
                return Optional.empty();
            }
            var gap = DeviceSignalGapControl.builder().siteId(row.siteId()).deviceId(row.deviceId())
                .registrationId(row.registrationId()).channelId(row.channelId())
                .channelRegistrationId(row.channelRegistrationId()).authVersion(source.get().authVersion())
                .sourceId(row.sourceId()).expectedCaptureEpoch(row.captureEpoch()).subscriptionEpoch(token.epoch())
                .gapReason(token.gapReason()).gapAt(EventUtcTimestamps.format(leases.databaseNow())).build();
            var result = writer.recordGapSubscribed(gap, token, () -> true);
            if (result.status() != DeviceSignalIngestResult.Status.ACCEPTED
                    && result.status() != DeviceSignalIngestResult.Status.DUPLICATE) {
                return Optional.empty();
            }
        }
        return transition(token, start ? State.STARTING : State.RELEASED, 0, null, null);
    }

    /** Bounded sweep for crashed, disabled or deleted devices. No inbound notification is synthesized. */
    public int recoverExpired(int limit, int budget, Duration ttl) {
        if (limit < 1 || limit > MAX_BATCH || budget < 1 || budget > MAX_BATCH || !valid(ttl)) {
            return 0;
        }
        var site = registry.currentSiteId();
        if (site.isEmpty()) {
            return 0;
        }
        int released = 0;
        for (var old : leases.expired(site.get(), limit)) {
            Optional<SubscriptionPermit> token = updateLease(Optional.empty(), () -> {
                var device = registry.resolveEventSourceForUpdate(old.deviceId(), null, old.registrationId(), null);
                if (device.isEmpty() || !"ONVIF".equals(device.get().protocol())
                        || !Objects.equals(old.siteId(), device.get().siteId())
                        || leases.lock(old.siteId(), old.registrationId()).filter(old::equals).isEmpty()) {
                    return Optional.empty();
                }
                var now = leases.databaseNow();
                return old.currentAt(now) ? Optional.empty() : fence(device.get(), old, old.policyDigest(), now, ttl);
            });
            if (token.flatMap(lease -> advance(lease, budget, false)).filter(t -> t.state() == State.RELEASED).isPresent()) {
                released++;
            }
        }
        return released;
    }

    private static boolean valid(Duration ttl) {
        return ttl != null && !ttl.isNegative() && !ttl.isZero() && ttl.compareTo(MAX_TTL) <= 0;
    }
}
