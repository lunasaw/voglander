package io.github.lunasaw.voglander.manager.manager;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore;
import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Binding;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore.InitialInvite;
import io.github.lunasaw.voglander.repository.cascade.ManagedCascadeStore;
import io.github.lunasaw.voglander.repository.cascade.ManagedCascadeStore.Agreement;
import io.github.lunasaw.voglander.repository.cascade.ManagedCascadeStore.Snapshot;

/** Transaction boundary for the single, explicitly configured managed peer. No network calls inside it. */
@Component
@ConditionalOnProperty(name = "voglander.cascade.managed-media.enabled", havingValue = "true")
@Import(ManagedCascadeStore.class)
public class ManagedCascadeManager {
    private final ManagedCascadeStore store;
    private final RegionalMediaAdmissions admissions;
    private final String site;
    private final String peer;
    private final CascadeAttemptStore.Leg localRole;

    public ManagedCascadeManager(ManagedCascadeStore store, RegionalMediaAdmissions admissions,
        @Value("${voglander.cascade.managed-peer.local-site}") String site,
        @Value("${voglander.cascade.managed-peer.peer-site}") String peer,
        @Value("${voglander.cascade.managed-peer.local-role}") String role) {
        if (site.isBlank() || peer.isBlank() || site.equals(peer)) throw new IllegalArgumentException("Invalid managed peer");
        this.store = store;
        this.admissions = admissions;
        this.site = site;
        this.peer = peer;
        this.localRole = CascadeAttemptStore.Leg.valueOf(role);
    }

    public record Leg(UUID attempt, String role, String site, String peer, UUID owner, String node,
                      String generation, String app, String stream, String lease) {
        private Binding binding() {
            var side = CascadeAttemptStore.Leg.valueOf(role);
            if (!(side == CascadeAttemptStore.Leg.UPPER ? "rtp" : "managed").equals(app)) {
                throw new IllegalArgumentException("Unexpected managed media application");
            }
            return new Binding(attempt, side, site, peer, owner, node, generation, "__defaultVhost__", app, stream, lease);
        }
    }

    public record Invite(String callId, String fromTag, String platformId, String channel, String address, int port,
                         String ssrc, String sdpHash) {
        private InitialInvite initial() {
            return new InitialInvite(callId, fromTag, platformId, channel, address, port, ssrc, sdpHash);
        }
    }

    public record Pair(Leg upper, Leg lower, Invite invite) {
        private Agreement agreement() {
            if (!"UPPER".equals(upper.role()) || !"LOWER".equals(lower.role())
                || !Objects.equals(upper.attempt(), lower.attempt())
                || !Objects.equals(upper.site(), lower.peer()) || !Objects.equals(lower.site(), upper.peer())) {
                throw new IllegalArgumentException("Unpaired managed media identity");
            }
            return new Agreement(upper.binding(), lower.binding(), invite.initial());
        }
    }

    public record Entry(Pair pair, String device, String phase, long revision) {}

    @Transactional(rollbackFor = Exception.class)
    public void stageUpper(Leg upper) {
        requireLocal(upper, "UPPER");
        store.stageUpper(upper.binding());
    }

    @Transactional(rollbackFor = Exception.class)
    public void pairUpper(Pair pair) {
        requireLocal(pair.upper(), "UPPER");
        store.pairUpper(pair.agreement());
    }

    @Transactional(rollbackFor = Exception.class)
    public void prepare(Pair pair) {
        requireLocal(pair.lower(), "LOWER");
        store.prepare(pair.agreement());
    }

    public Pair ticket(Invite actual) {
        var pair = toPair(store.ticket(actual.initial()));
        requireLocal(pair.lower(), "LOWER");
        return pair;
    }

    @Transactional(rollbackFor = Exception.class)
    public void admit(Pair pair, String device) {
        var lower = pair.lower();
        requireLocal(lower, "LOWER");
        var agreement = pair.agreement();
        // reserve() acquires the singleton writer lock as the transaction's first statement.
        var claim = admissions.reserve(lower.lease(), device, Set.of(Operation.ONVIF_PULL, Operation.GB_SEND));
        if (!lower.node().equals(claim.nodeId())) throw new IllegalStateException("Managed media placement changed");
        store.bindLower(agreement, device);
    }

    /** The media call is permitted only after this standalone, single-use slot has committed. */
    @Transactional(propagation = Propagation.NEVER)
    public boolean start(Leg leg) {
        requireLocal(leg, leg.role());
        return store.start(leg.binding());
    }

    @Transactional(propagation = Propagation.NEVER)
    public boolean stop(Leg leg) {
        requireLocal(leg, leg.role());
        return store.stop(leg.binding());
    }

    public Optional<Entry> find(UUID attempt, String role) {
        if (!localRole.name().equals(role)) return Optional.empty();
        return store.find(attempt, localRole).filter(this::matchesSite).map(ManagedCascadeManager::toEntry);
    }

    public Optional<Leg> upperByStream(String stream) {
        if (localRole != CascadeAttemptStore.Leg.UPPER) return Optional.empty();
        return store.upperByStream(site, peer, stream).map(ManagedCascadeManager::toLeg);
    }

    public List<Leg> stoppingReceivers() {
        if (localRole != CascadeAttemptStore.Leg.UPPER) return List.of();
        return store.stoppingReceivers(site, peer).stream().map(ManagedCascadeManager::toLeg).toList();
    }

    /** Only a terminal stop response from this receiver's supervisor may end local retries. */
    @Transactional(rollbackFor = Exception.class)
    public boolean receiverStopped(Leg leg) {
        if (localRole != CascadeAttemptStore.Leg.UPPER || !"UPPER".equals(leg.role())) return false;
        requireLocal(leg, "UPPER");
        return store.receiverStopped(leg.binding());
    }

    public Optional<Entry> byStream(String stream, String role) {
        if (!localRole.name().equals(role)) return Optional.empty();
        return store.byStream(stream, localRole).filter(this::matchesSite).map(ManagedCascadeManager::toEntry);
    }

    public List<Entry> pending(String role) {
        if (!localRole.name().equals(role)) return List.of();
        return store.pending(localRole).stream().filter(this::matchesSite).map(ManagedCascadeManager::toEntry).toList();
    }

    /** Only the recovery service, after validating a fresh second pair of terminal proofs. */
    @Transactional(rollbackFor = Exception.class)
    public boolean release(Entry expected) {
        if (localRole != CascadeAttemptStore.Leg.LOWER || expected.device() == null) return false;
        requireLocal(expected.pair().lower(), "LOWER");
        return store.release(new Snapshot(expected.pair().agreement(), expected.device(), expected.phase(), expected.revision()));
    }

    private void requireLocal(Leg leg, String role) {
        if (!localRole.name().equals(role) || !role.equals(leg.role()) || !site.equals(leg.site()) || !peer.equals(leg.peer())) {
            throw new IllegalArgumentException("Unexpected managed media peer");
        }
    }

    private boolean matchesSite(Snapshot snapshot) {
        var leg = localRole == CascadeAttemptStore.Leg.LOWER ? snapshot.agreement().lower() : snapshot.agreement().upper();
        return site.equals(leg.siteId()) && peer.equals(leg.peerId());
    }

    private static Leg toLeg(Binding b) {
        return new Leg(b.attemptId(), b.leg().name(), b.siteId(), b.peerId(), b.ownerEpoch(), b.nodeId(), b.nodeEpoch(),
            b.app(), b.streamId(), b.leaseId());
    }

    private static Pair toPair(Agreement agreement) {
        var i = agreement.invite();
        return new Pair(toLeg(agreement.upper()), toLeg(agreement.lower()), new Invite(i.callId(), i.fromTag(),
            i.platformId(), i.mappedChannel(), i.destinationIp(), i.destinationPort(), i.ssrc(), i.exactSdpSha256()));
    }

    private static Entry toEntry(Snapshot snapshot) {
        return new Entry(toPair(snapshot.agreement()), snapshot.device(), snapshot.phase(), snapshot.revision());
    }
}
