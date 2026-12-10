package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore;
import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Binding;
import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore.InitialInvite;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore.IssuedTicket;
import lombok.extern.slf4j.Slf4j;

/**
 * Receiver-side admission for the initial INVITE of a managed cascade peer. It runs before any
 * media resource is acquired. Requests from other platforms are ordinary and never touch the
 * database. A managed request is admitted only when the server-side trusted context vouches for
 * the peer and its current generation, and one local transaction spends the ticket issued for
 * exactly this INVITE and fixes the lower resource relation. Anything else is rejected.
 */
@Slf4j
public final class CascadeManagedAdmission {
    public enum Decision { ORDINARY, ADMITTED, REPLAY, REJECTED }

    /** The facts of the received initial INVITE, taken from the transaction and the raw SDP octets. */
    public record Request(String platformId, String channelId, String callId, String fromTag, String remoteIp,
                          String destinationIp, int destinationPort, String ssrc, byte[] sdp) {
    }

    /** Local media resource and generation vouched for by the media node, never by the request. */
    public record LocalLease(String nodeId, String nodeEpoch, String vhost, String app, String streamId,
                             UUID ownerEpoch, UUID leaseId) {
    }

    /** Peer identity and generation established by a server-side authenticated channel. */
    public record Attestation(String peerSite, UUID peerOwnerEpoch, LocalLease lease) {
    }

    /** Production connection that maps an INVITE to an authenticated peer. Absent means reject. */
    @FunctionalInterface
    public interface TrustedPeer {
        Optional<Attestation> attest(Request request);
    }

    /** Used when no production identity is wired: every managed request is rejected. */
    public static final TrustedPeer NO_TRUSTED_PEER = request -> Optional.empty();

    private static final long ADMISSION_BUDGET_MS = 2_000L;

    private final DataSource dataSource;
    private final String localSite;
    private final String peerSite;
    private final String upperPlatformId;
    private final TrustedPeer trusted;
    private final LongSupplier clock;
    private final CascadeInviteTicketStore tickets = new CascadeInviteTicketStore();
    private final CascadeAttemptStore bindings;

    public CascadeManagedAdmission(DataSource dataSource, String localSite, String peerSite, String upperPlatformId,
                                   TrustedPeer trusted, LongSupplier clock) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.localSite = Objects.requireNonNull(localSite);
        this.peerSite = Objects.requireNonNull(peerSite);
        this.upperPlatformId = Objects.requireNonNull(upperPlatformId);
        this.trusted = trusted == null ? NO_TRUSTED_PEER : trusted;
        this.clock = Objects.requireNonNull(clock);
        this.bindings = new CascadeAttemptStore(dataSource);
    }

    /** The identity a ticket is issued for; the SDP is bound by its exact octets. */
    public static InitialInvite identity(Request request) {
        return new InitialInvite(request.callId(), request.fromTag(), request.platformId(), request.channelId(),
            request.destinationIp(), request.destinationPort(), request.ssrc(), sha256(request.sdp()));
    }

    /** Decide before any media resource is acquired. Only ADMITTED and REPLAY may proceed. */
    public Decision admit(Request request) {
        if (!upperPlatformId.equals(request.platformId())) {
            return Decision.ORDINARY;
        }
        try {
            return admitManaged(request);
        } catch (SQLException | RuntimeException e) {
            log.warn("Managed INVITE rejected, platformId={}, callId={}, reason={}", request.platformId(),
                request.callId(), e.toString());
            return Decision.REJECTED;
        }
    }

    private Decision admitManaged(Request request) throws SQLException {
        long now = clock.getAsLong();
        InitialInvite received = identity(request);
        Attestation proof = trusted.attest(request).orElse(null);
        if (proof == null || proof.lease() == null || !peerSite.equals(proof.peerSite())) {
            return reject(request, "no trusted peer identity");
        }
        try (Connection conn = dataSource.getConnection()) {
            IssuedTicket issued = tickets.find(conn, localSite, peerSite, received).orElse(null);
            if (issued == null) {
                return reject(request, "no ticket for this INVITE");
            }
            if (!issued.offer().peerOwnerEpoch().equals(proof.peerOwnerEpoch())) {
                return reject(request, "peer generation is not current");
            }
            if (issued.used()) {
                return isSameBinding(issued, proof.lease()) ? Decision.REPLAY : reject(request, "ticket spent");
            }
            return reserve(conn, request, issued, received, proof.lease(), now);
        }
    }

    private Decision reserve(Connection conn, Request request, IssuedTicket issued, InitialInvite received,
                             LocalLease lease, long now) throws SQLException {
        conn.setAutoCommit(false);
        try {
            Binding resource = new Binding(issued.offer().attemptId(), Leg.LOWER, localSite, peerSite,
                lease.ownerEpoch(), lease.nodeId(), lease.nodeEpoch(), lease.vhost(), lease.app(), lease.streamId(),
                lease.leaseId().toString());
            boolean bound = tickets.bindLower(conn, bindings, issued.offer(), received, resource, now);
            if (!bound || clock.getAsLong() - now > ADMISSION_BUDGET_MS) {
                conn.rollback();
                return reject(request, bound ? "admission timed out" : "ticket not usable");
            }
            conn.commit();
            return Decision.ADMITTED;
        } catch (SQLException | RuntimeException e) {
            conn.rollback();
            throw e;
        }
    }

    private boolean isSameBinding(IssuedTicket issued, LocalLease lease) throws SQLException {
        return bindings.find(issued.offer().attemptId(), Leg.LOWER)
            .map(snapshot -> snapshot.binding())
            .filter(b -> b.nodeId().equals(lease.nodeId()) && b.nodeEpoch().equals(lease.nodeEpoch())
                && b.vhost().equals(lease.vhost()) && b.app().equals(lease.app())
                && b.streamId().equals(lease.streamId()))
            .isPresent();
    }

    private static Decision reject(Request request, String reason) {
        log.warn("Managed INVITE rejected, platformId={}, callId={}, reason={}", request.platformId(),
            request.callId(), reason);
        return Decision.REJECTED;
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
