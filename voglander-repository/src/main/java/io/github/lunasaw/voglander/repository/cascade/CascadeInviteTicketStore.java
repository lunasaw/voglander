package io.github.lunasaw.voglander.repository.cascade;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Binding;
import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg;

/**
 * Database half of a one-use managed initial INVITE. Callers must authenticate the
 * peer and validate the actual SIP transaction before entering this boundary.
 * This is not authority for existing dialogs, RTP mutation or lease recovery.
 */
public final class CascadeInviteTicketStore {
    private static final long MAX_LIFETIME_MS = 30_000L;

    public record PeerOffer(UUID attemptId, String localSite, String peerSite, UUID peerOwnerEpoch) {
        public PeerOffer {
            Objects.requireNonNull(attemptId);
            Objects.requireNonNull(peerOwnerEpoch);
            text(localSite, 128);
            text(peerSite, 128);
            if (localSite.equals(peerSite)) {
                throw new IllegalArgumentException("The two sites must be distinct");
            }
        }
    }

    public record InitialInvite(String callId, String fromTag, String platformId, String mappedChannel,
                                String destinationIp, int destinationPort, String ssrc, String exactSdpSha256) {
        public InitialInvite {
            text(callId, 192);
            text(fromTag, 128);
            digits(platformId, 20);
            digits(mappedChannel, 20);
            digits(ssrc, 10);
            text(destinationIp, 64);
            if (destinationPort < 1024 || destinationPort > 65535
                || exactSdpSha256 == null || !exactSdpSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid initial INVITE identity");
            }
        }

        public String digest() {
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
            for (String value : new String[] {"voglander-managed-invite-v1", callId, fromTag, platformId,
                mappedChannel, destinationIp, Integer.toString(destinationPort), ssrc, exactSdpSha256}) {
                byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(utf8.length).array());
                digest.update(utf8);
            }
            return HexFormat.of().formatHex(digest.digest());
        }
    }

    /** Prepare only for the exact persisted authenticated UPPER offer. No auth over SIP is substituted here. */
    public boolean prepare(Connection conn, PeerOffer offer, InitialInvite expected, long now, long expires) throws SQLException {
        if (now <= 0 || expires <= now || expires - now > MAX_LIFETIME_MS) {
            return false;
        }
        try (PreparedStatement stmt = conn.prepareStatement("""
            INSERT INTO tb_cascade_invite_ticket (attempt_id,local_site,peer_site,peer_owner_epoch,invite_digest,expires_ms)
            SELECT attempt_id,local_site,peer_site,peer_owner_epoch,?,?
            FROM tb_cascade_peer_offer
            WHERE attempt_id=? AND local_site=? AND peer_site=? AND peer_owner_epoch=? AND peer_role='UPPER'
            """)) {
            stmt.setString(1, expected.digest());
            stmt.setLong(2, expires);
            identity(stmt, 3, offer);
            return stmt.executeUpdate() == 1;
        }
    }

    /**
     * Use the same local transaction for ticket consumption, reservation and resource
     * binding. A false result authorizes nothing; callers must roll back on any error.
     */
    public boolean bindLower(Connection conn, CascadeAttemptStore bindings, PeerOffer offer, InitialInvite received,
        Binding localResource, long now) throws SQLException {
        if (conn.getAutoCommit()) {
            throw new IllegalArgumentException("Ticket consumption requires an explicit transaction");
        }
        if (now <= 0 || localResource.leg() != Leg.LOWER || !offer.attemptId().equals(localResource.attemptId())
            || !offer.localSite().equals(localResource.siteId()) || !offer.peerSite().equals(localResource.peerId())) {
            return false;
        }
        try (PreparedStatement stmt = conn.prepareStatement("""
            UPDATE tb_cascade_invite_ticket SET used_ms=?
            WHERE attempt_id=? AND local_site=? AND peer_site=? AND peer_owner_epoch=?
                AND invite_digest=? AND expires_ms>? AND used_ms IS NULL
            """)) {
            stmt.setLong(1, now);
            identity(stmt, 2, offer);
            stmt.setString(6, received.digest());
            stmt.setLong(7, now);
            if (stmt.executeUpdate() != 1) {
                return false;
            }
        }
        bindings.bind(conn, localResource);
        return true;
    }

    /** A ticket backed by the persisted UPPER offer, with its current use state. */
    public record IssuedTicket(PeerOffer offer, boolean used) {
    }

    /**
     * Read-only lookup of the ticket for exactly this INVITE identity. Only a ticket whose
     * attempt, sites and owner epoch still match a persisted UPPER offer is returned.
     */
    public Optional<IssuedTicket> find(Connection conn, String localSite, String peerSite, InitialInvite received)
        throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("""
            SELECT t.attempt_id, t.peer_owner_epoch, t.used_ms
            FROM tb_cascade_invite_ticket t
            JOIN tb_cascade_peer_offer o
                ON o.attempt_id=t.attempt_id AND o.local_site=t.local_site
                AND o.peer_site=t.peer_site AND o.peer_owner_epoch=t.peer_owner_epoch
            WHERE t.local_site=? AND t.peer_site=? AND t.invite_digest=? AND o.peer_role='UPPER'
            """)) {
            stmt.setString(1, localSite);
            stmt.setString(2, peerSite);
            stmt.setString(3, received.digest());
            try (ResultSet rows = stmt.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                PeerOffer offer = new PeerOffer(UUID.fromString(rows.getString(1)), localSite, peerSite,
                    UUID.fromString(rows.getString(2)));
                boolean used = rows.getObject(3) != null;
                return Optional.of(new IssuedTicket(offer, used));
            }
        }
    }

    private static void identity(PreparedStatement stmt, int offset, PeerOffer offer) throws SQLException {
        stmt.setString(offset, offer.attemptId().toString());
        stmt.setString(offset + 1, offer.localSite());
        stmt.setString(offset + 2, offer.peerSite());
        stmt.setString(offset + 3, offer.peerOwnerEpoch().toString());
    }

    private static void digits(String value, int width) {
        if (value == null || value.length() != width || !value.matches("[0-9]+")) {
            throw new IllegalArgumentException("Invalid SIP/RTP identifier");
        }
    }

    private static void text(String value, int limit) {
        if (value == null || value.isBlank() || value.length() > limit || !value.equals(value.strip())
            || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid managed INVITE field");
        }
    }
}
