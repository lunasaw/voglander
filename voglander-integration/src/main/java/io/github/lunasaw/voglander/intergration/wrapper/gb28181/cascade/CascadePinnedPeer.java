package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeManagedAdmission.Attestation;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeManagedAdmission.LocalLease;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeManagedAdmission.Request;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeManagedAdmission.TrustedPeer;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore;
import lombok.extern.slf4j.Slf4j;

/**
 * Production trusted peer. The peer is the single operator-pinned site whose certificate
 * authenticates the managed control plane. Its owner generation is the one it registered over
 * that channel for the attempt whose ticket was prepared, over the same channel, for exactly this
 * INVITE. Nothing is taken from SIP headers or SDP. The local lease and media node generation
 * must be vouched for by a {@link LocalMediaGeneration}; without one nothing is attested.
 *
 * <p><b>PRODUCTION GAP (as of 1.0.30):</b> No implementation of {@code LocalMediaGeneration} exists.
 * ZLM {@code mediaServerId} is stable across restarts and cannot serve as a restart-unique node
 * generation. Without a media generation source, {@link #attest(Request)} always returns
 * {@code Optional.empty()}, causing every managed INVITE to be rejected with
 * {@code Decision.REJECTED} before any media resource is allocated.
 *
 * <p>See {@code docs/cascade/trusted-generation-gap-analysis.md} for required prerequisites.
 */
@Slf4j
public final class CascadePinnedPeer implements TrustedPeer {

    /**
     * Media node side of the attestation: the exact local lease and current node generation.
     *
     * <p><b>CONTRACT:</b> Must return the exact ZLM stream identity (nodeId, restart-unique nodeEpoch,
     * vhost, app, streamId) and lease UUID. Never construct from SIP headers, SDP, or stable
     * {@code mediaServerId}. The node epoch must be unique per ZLM process start to fence
     * in-flight commands after crash/restart.
     *
     * <p><b>NOT IMPLEMENTED:</b> No Spring Bean provides this interface. All managed requests
     * are rejected until a production implementation is wired.
     */
    @FunctionalInterface
    public interface LocalMediaGeneration {
        Optional<LocalLease> lease(Request request, UUID attemptId);
    }

    private final DataSource dataSource;
    private final String localSite;
    private final String peerSite;
    private final LocalMediaGeneration media;
    private final CascadeInviteTicketStore tickets = new CascadeInviteTicketStore();

    public CascadePinnedPeer(DataSource dataSource, String localSite, String peerSite, LocalMediaGeneration media) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.localSite = Objects.requireNonNull(localSite);
        this.peerSite = Objects.requireNonNull(peerSite);
        this.media = media;
    }

    public boolean attestsMedia() {
        return media != null;
    }

    @Override
    public Optional<Attestation> attest(Request request) {
        if (media == null) {
            return Optional.empty();
        }
        try (Connection conn = dataSource.getConnection()) {
            var issued = tickets.find(conn, localSite, peerSite, CascadeManagedAdmission.identity(request));
            if (issued.isEmpty()) {
                return Optional.empty();
            }
            var offer = issued.get().offer();
            return media.lease(request, offer.attemptId())
                .map(lease -> new Attestation(peerSite, offer.peerOwnerEpoch(), lease));
        } catch (SQLException | RuntimeException e) {
            log.warn("Managed peer attestation unavailable, callId={}, reason={}", request.callId(), e.toString());
            return Optional.empty();
        }
    }
}
