package io.github.lunasaw.voglander.repository.cascade;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Binding;
import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore.InitialInvite;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore.PeerOffer;
import io.github.lunasaw.voglander.repository.cascade.CascadeMediaLifecycleStore.Phase;

/**
 * The peer agreement and regional reservation must share the manager's transaction.
 * JdbcTemplate exposes its Spring-bound connection to the existing ticket/fence primitives.
 */
public final class ManagedCascadeStore {
    private static final String VHOST = "__defaultVhost__";
    private static final String RECEIVER_IDENTITY = """
        f.site_id=? AND f.peer_id=? AND f.leg='UPPER' AND f.media_app='rtp'
        AND f.media_vhost='__defaultVhost__' AND f.lease_id IS NULL AND f.revision=0
        AND f.attempt_id=s.attempt_id AND f.leg=s.leg AND f.owner_epoch=s.owner_epoch
        """;
    private static final String READ_RECEIVER = """
        SELECT f.attempt_id, f.owner_epoch, f.node_id, f.node_epoch, f.stream_id, f.site_id, f.peer_id
        FROM tb_cascade_receiver r JOIN tb_cascade_attempt_fence f
          ON f.attempt_id=r.attempt_id AND f.stream_id=r.stream_id
        JOIN tb_cascade_media_lifecycle s ON
        """ + RECEIVER_IDENTITY;
    private static final RowMapper<Binding> RECEIVER = (r, index) -> new Binding(UUID.fromString(r.getString("attempt_id")),
        Leg.UPPER, r.getString("site_id"), r.getString("peer_id"), UUID.fromString(r.getString("owner_epoch")),
        r.getString("node_id"), r.getString("node_epoch"), VHOST, "rtp", r.getString("stream_id"), null);
    private static final String READ_ENTRY = """
        SELECT p.*,s.phase,s.revision FROM tb_cascade_media_pair p
          JOIN tb_cascade_media_lifecycle s ON s.attempt_id=p.attempt_id AND s.leg=p.leg
          JOIN tb_cascade_attempt_fence f ON f.attempt_id=p.attempt_id AND f.leg=p.leg
        WHERE s.owner_epoch=f.owner_epoch AND f.revision=p.released AND f.media_vhost='__defaultVhost__'
          AND ((p.leg='UPPER' AND f.site_id=p.upper_site AND f.peer_id=p.lower_site AND f.owner_epoch=p.upper_owner
            AND f.node_id=p.upper_node AND f.node_epoch=p.upper_epoch AND f.media_app='rtp'
            AND f.stream_id=p.upper_stream AND f.lease_id IS NULL)
          OR (p.leg='LOWER' AND f.site_id=p.lower_site AND f.peer_id=p.upper_site AND f.owner_epoch=p.lower_owner
            AND f.node_id=p.lower_node AND f.node_epoch=p.lower_epoch AND f.media_app='managed'
            AND f.stream_id=p.lower_stream AND f.lease_id=p.lease_id AND p.device_id IS NOT NULL))
        """;
    private static final RowMapper<Snapshot> SNAPSHOT = (r, index) ->
        new Snapshot(readAgreement(r), r.getString("device_id"),
            r.getInt("released") == 1 ? "RELEASED" : r.getString("phase"), r.getLong("revision"));

    private final JdbcTemplate jdbc;
    private final CascadeAttemptStore attempts;
    private final CascadeInviteTicketStore tickets = new CascadeInviteTicketStore();
    private final CascadeMediaLifecycleStore lifecycle;

    public ManagedCascadeStore(DataSource source) {
        jdbc = new JdbcTemplate(source);
        attempts = new CascadeAttemptStore(source);
        lifecycle = new CascadeMediaLifecycleStore(source);
    }

    public record Agreement(Binding upper, Binding lower, InitialInvite invite) {
        PeerOffer offer() {
            return new PeerOffer(lower.attemptId(), lower.siteId(), upper.siteId(), upper.ownerEpoch());
        }
    }
    public record Snapshot(Agreement agreement, String device, String phase, long revision) {}

    public void stageUpper(Binding upper) {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            attempts.bind(connection, upper);
            lifecycle.stage(connection, upper, null);
            return null;
        });
        require(jdbc.update("INSERT INTO tb_cascade_receiver (attempt_id,stream_id) VALUES (?,?)",
            upper.attemptId().toString(), upper.streamId()) == 1);
    }

    /** Staging precedes the RTP port assignment and creation of the exact INVITE. */
    public Optional<Binding> upperByStream(String site, String peer, String stream) {
        return jdbc.query(READ_RECEIVER + " WHERE r.stream_id=?", RECEIVER, site, peer, stream)
            .stream().findFirst().filter(row -> row.streamId().equals(stream));
    }

    public List<Binding> stoppingReceivers(String site, String peer) {
        return jdbc.query(READ_RECEIVER + """
            WHERE r.stop_confirmed=0 AND s.phase='EVIDENCE_PENDING' ORDER BY r.attempt_id
            """, RECEIVER, site, peer);
    }

    /** Never rewrite the binding or the evidence state that serves peer proof requests. */
    public boolean receiverStopped(Binding upper) {
        return jdbc.update("""
            UPDATE tb_cascade_receiver SET stop_confirmed=1
            WHERE attempt_id=? AND stream_id=? AND stop_confirmed=0 AND EXISTS (
                SELECT 1 FROM tb_cascade_attempt_fence f JOIN tb_cascade_media_lifecycle s ON
            """ + RECEIVER_IDENTITY + """
                WHERE f.attempt_id=tb_cascade_receiver.attempt_id AND f.stream_id=tb_cascade_receiver.stream_id
                  AND f.owner_epoch=? AND f.node_id=? AND f.node_epoch=? AND s.phase='EVIDENCE_PENDING')
            """, upper.attemptId().toString(), upper.streamId(), upper.siteId(), upper.peerId(),
            upper.ownerEpoch().toString(), upper.nodeId(), upper.nodeEpoch()) == 1;
    }

    public void pairUpper(Agreement agreement) {
        insert(agreement, Leg.UPPER);
        var upper = agreement.upper();
        require(find(upper.attemptId(), Leg.UPPER).filter(s -> s.agreement().equals(agreement)
            && Phase.MUTATION_POSSIBLE.name().equals(s.phase())).isPresent());
    }

    public void prepare(Agreement agreement) {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            long now = System.currentTimeMillis();
            require(tickets.prepare(connection, agreement.offer(), agreement.invite(), now, now + CascadeInviteTicketStore.MAX_LIFETIME_MS));
            return null;
        });
        insert(agreement, Leg.LOWER);
    }

    private void insert(Agreement agreement, Leg role) {
        var u = agreement.upper();
        var l = agreement.lower();
        var i = agreement.invite();
        require(jdbc.update("""
            INSERT INTO tb_cascade_media_pair
              (attempt_id,leg,upper_site,lower_site,upper_owner,lower_owner,upper_node,lower_node,upper_epoch,lower_epoch,
               upper_stream,lower_stream,lease_id,call_id,from_tag,platform_id,mapped_channel,destination_ip,
               destination_port,ssrc,sdp_sha256,invite_digest)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, u.attemptId().toString(), role.name(), u.siteId(), l.siteId(), u.ownerEpoch().toString(),
            l.ownerEpoch().toString(), u.nodeId(), l.nodeId(), u.nodeEpoch(), l.nodeEpoch(), u.streamId(), l.streamId(),
            l.leaseId(), i.callId(), i.fromTag(), i.platformId(), i.mappedChannel(), i.destinationIp(),
            i.destinationPort(), i.ssrc(), i.exactSdpSha256(), i.digest()) == 1);
    }

    public Agreement ticket(InitialInvite invite) {
        var pairs = jdbc.query("""
            SELECT p.* FROM tb_cascade_media_pair p
            JOIN tb_cascade_invite_ticket t ON t.attempt_id=p.attempt_id AND t.invite_digest=p.invite_digest
                AND t.local_site=p.lower_site AND t.peer_site=p.upper_site AND t.peer_owner_epoch=p.upper_owner
            JOIN tb_cascade_peer_offer o ON o.attempt_id=t.attempt_id AND o.local_site=t.local_site
                AND o.peer_site=t.peer_site AND o.peer_owner_epoch=t.peer_owner_epoch AND o.peer_role='UPPER'
            WHERE p.leg='LOWER' AND p.device_id IS NULL AND p.invite_digest=? AND t.used_ms IS NULL AND t.expires_ms>?
            """, (r, index) -> readAgreement(r), invite.digest(), System.currentTimeMillis());
        require(pairs.size() == 1 && invite.equals(pairs.get(0).invite()));
        return pairs.get(0);
    }

    /** Pin the precise, newly reserved row. Generic activation and release never mutate a managed pin. */
    public void bindLower(Agreement agreement, String device) {
        var lower = agreement.lower();
        require(agreement.equals(ticket(agreement.invite())));
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            require(tickets.bindLower(connection, attempts, agreement.offer(), agreement.invite(), lower, System.currentTimeMillis()));
            lifecycle.stage(connection, lower, device);
            return null;
        });
        require(jdbc.update("""
            UPDATE tb_regional_media_lease SET releasable_before=-1
            WHERE lease_id=? AND node_id=? AND device_id=? AND operation='GB_SEND+ONVIF_PULL' AND releasable_before=0
            """, lower.leaseId(), lower.nodeId(), device) == 1);
        require(jdbc.update("""
            UPDATE tb_cascade_media_pair SET device_id=?,
                lease_created_at=(SELECT created_at FROM tb_regional_media_lease WHERE lease_id=?)
            WHERE attempt_id=? AND leg='LOWER' AND lease_id=? AND device_id IS NULL
            """, device, lower.leaseId(), lower.attemptId().toString(), lower.leaseId()) == 1);
    }

    public boolean start(Binding local) {
        try {
            return lifecycle.recordPairedMutationPossible(local, 0);
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot commit managed media intent", failure);
        }
    }

    public boolean stop(Binding local) {
        try {
            return lifecycle.requireEvidence(local, 1)
                || lifecycle.find(local).filter(s -> s.phase() == Phase.EVIDENCE_PENDING).isPresent();
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot record managed stop", failure);
        }
    }

    public Optional<Snapshot> find(UUID attempt, Leg leg) {
        return jdbc.query(READ_ENTRY + " AND p.attempt_id=? AND p.leg=?", SNAPSHOT, attempt.toString(), leg.name())
            .stream().findFirst();
    }

    public Optional<Snapshot> byStream(String stream, Leg leg) {
        String selector = leg == Leg.UPPER ? " AND p.upper_stream=?" : " AND p.lower_stream=?";
        return jdbc.query(READ_ENTRY + " AND p.leg=?" + selector, SNAPSHOT, leg.name(), stream).stream().findFirst();
    }

    public List<Snapshot> pending(Leg role) {
        return jdbc.query(READ_ENTRY + " AND p.leg=? AND p.released=0 ORDER BY p.attempt_id", SNAPSHOT, role.name());
    }

    /** Called only after two independent, generation-bound terminal observations by the recovery service. */
    public boolean release(Snapshot expected) {
        var local = expected.agreement().lower();
        String attempt = local.attemptId().toString();
        if (!Phase.EVIDENCE_PENDING.name().equals(expected.phase())) return false;
        // Serialize concurrent recoverers before reading, including SQLite DEFERRED transactions.
        jdbc.update("UPDATE tb_cascade_media_pair SET released=released WHERE attempt_id=? AND leg='LOWER' AND released=0", attempt);
        if (find(local.attemptId(), Leg.LOWER).filter(expected::equals).isEmpty()) return false;

        int deleted = jdbc.update("""
            DELETE FROM tb_regional_media_lease
            WHERE lease_id=? AND device_id=? AND node_id=? AND operation='GB_SEND+ONVIF_PULL' AND releasable_before=-1
              AND EXISTS (SELECT 1 FROM tb_cascade_media_pair p
                JOIN tb_cascade_media_lifecycle s ON s.attempt_id=p.attempt_id AND s.leg=p.leg
                WHERE p.attempt_id=? AND p.leg='LOWER' AND p.released=0 AND p.device_id=? AND p.lease_id=?
                  AND p.lease_created_at=tb_regional_media_lease.created_at
                  AND s.phase='EVIDENCE_PENDING' AND s.owner_epoch=? AND s.revision=?)
            """, local.leaseId(), expected.device(), local.nodeId(), attempt, expected.device(), local.leaseId(),
            local.ownerEpoch().toString(), expected.revision());
        if (deleted == 0) return false;
        require(deleted == 1 && Boolean.TRUE.equals(jdbc.execute(
            (ConnectionCallback<Boolean>) connection -> attempts.advance(connection, local, 0))));
        require(jdbc.update("""
            UPDATE tb_cascade_media_pair SET released=1
            WHERE attempt_id=? AND leg='LOWER' AND released=0 AND lease_id=? AND invite_digest=?
            """, attempt, local.leaseId(), expected.agreement().invite().digest()) == 1);
        return true;
    }

    private static Agreement readAgreement(ResultSet r) throws SQLException {
        UUID attempt = UUID.fromString(r.getString("attempt_id"));
        String upper = r.getString("upper_site");
        String lower = r.getString("lower_site");
        var u = new Binding(attempt, Leg.UPPER, upper, lower, UUID.fromString(r.getString("upper_owner")),
            r.getString("upper_node"), r.getString("upper_epoch"), VHOST, "rtp", r.getString("upper_stream"), null);
        var l = new Binding(attempt, Leg.LOWER, lower, upper, UUID.fromString(r.getString("lower_owner")),
            r.getString("lower_node"), r.getString("lower_epoch"), VHOST, "managed", r.getString("lower_stream"),
            r.getString("lease_id"));
        var invite = new InitialInvite(r.getString("call_id"), r.getString("from_tag"), r.getString("platform_id"),
            r.getString("mapped_channel"), r.getString("destination_ip"), r.getInt("destination_port"),
            r.getString("ssrc"), r.getString("sdp_sha256"));
        require(invite.digest().equals(r.getString("invite_digest")));
        return new Agreement(u, l, invite);
    }

    private static void require(boolean matched) {
        if (!matched) throw new IllegalStateException("Managed cascade identity or state mismatch");
    }
}
