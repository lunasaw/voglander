package io.github.lunasaw.voglander.repository.cascade;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Binding;
import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg;

/**
 * Durable bookkeeping before a managed side effect, not a media generation fence.
 * This primitive neither calls a media node nor authorizes lease release.
 */
public final class CascadeMediaLifecycleStore {
    private static final String IDENTITY = """
        attempt_id=? AND leg=? AND owner_epoch=? AND site_id=? AND peer_id=? AND node_id=? AND node_epoch=?
            AND media_vhost=? AND media_app=? AND stream_id=?
        """;
    private final DataSource dataSource;

    public enum Phase { RESERVED, MUTATION_POSSIBLE, EVIDENCE_PENDING }
    public record State(Phase phase, long revision) {}

    public CascadeMediaLifecycleStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);
    }

    /**
     * Inside the existing reserve/bind transaction. Only a brand-new combined pending
     * lease may be pinned. If this throws, the caller must abort the entire transaction.
     * A pinned lease cannot be taken by the legacy 120s stale-pending delete.
     */
    public void stage(Connection conn, Binding binding, String localDeviceId) throws SQLException {
        if (conn.getAutoCommit() || (binding.leg() == Leg.LOWER) != (localDeviceId != null)) {
            throw new IllegalArgumentException("Managed staging needs the original explicit binding transaction");
        }
        var savepoint = conn.setSavepoint();
        try {
            try (PreparedStatement stmt = conn.prepareStatement("""
                INSERT INTO tb_cascade_media_lifecycle (attempt_id,leg,owner_epoch,phase)
                SELECT attempt_id,leg,owner_epoch,'RESERVED' FROM tb_cascade_attempt_fence WHERE
                """ + bindingPredicate(binding))) {
                bindIdentity(stmt, binding);
                requireOne(stmt.executeUpdate());
            }
            if (binding.leg() == Leg.LOWER) {
                try (PreparedStatement stmt = conn.prepareStatement("""
                    UPDATE tb_regional_media_lease SET releasable_before=0
                    WHERE lease_id=? AND device_id=? AND node_id=? AND operation='GB_SEND+ONVIF_PULL'
                        AND releasable_before>0
                    """)) {
                    stmt.setString(1, binding.leaseId());
                    stmt.setString(2, localDeviceId);
                    stmt.setString(3, binding.nodeId());
                    requireOne(stmt.executeUpdate());
                }
            }
            conn.releaseSavepoint(savepoint);
        } catch (SQLException | RuntimeException failure) {
            try {
                conn.rollback(savepoint);
            } catch (SQLException rollback) {
                failure.addSuppressed(rollback);
            }
            throw failure;
        }
    }

    /** Consume the only start slot and commit before any external media operation. Never retry a spent slot. */
    public boolean recordMutationPossible(Binding binding, long revision) throws SQLException {
        return transition(binding, Phase.RESERVED, Phase.MUTATION_POSSIBLE, revision, false);
    }

    /** The live path additionally requires the exact paired reservation, including its creation time. */
    boolean recordPairedMutationPossible(Binding binding, long revision) throws SQLException {
        return transition(binding, Phase.RESERVED, Phase.MUTATION_POSSIBLE, revision, true);
    }

    /** Reports uncertainty, including after a stop attempt. This is never terminal or eligible for release. */
    public boolean requireEvidence(Binding binding, long revision) throws SQLException {
        return transition(binding, Phase.MUTATION_POSSIBLE, Phase.EVIDENCE_PENDING, revision, false);
    }

    public Optional<State> find(Binding binding) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement("""
                SELECT s.phase,s.revision FROM tb_cascade_media_lifecycle s
                WHERE EXISTS (SELECT 1 FROM tb_cascade_attempt_fence WHERE
                """ + bindingPredicate(binding) + """
                    AND s.attempt_id=attempt_id AND s.leg=leg AND s.owner_epoch=owner_epoch)
                """)) {
            bindIdentity(stmt, binding);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? Optional.of(new State(Phase.valueOf(rs.getString(1)), rs.getLong(2))) : Optional.empty();
            }
        }
    }

    private boolean transition(Binding binding, Phase from, Phase to, long revision, boolean paired) throws SQLException {
        if (revision < 0 || revision == Long.MAX_VALUE) {
            return false;
        }
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            boolean confirmPin = binding.leg() == Leg.LOWER && from == Phase.RESERVED;
            String pin = paired ? """
                 AND EXISTS (SELECT 1 FROM tb_regional_media_lease l JOIN tb_cascade_media_pair p
                     ON l.lease_id=p.lease_id AND l.device_id=p.device_id AND l.created_at=p.lease_created_at
                     WHERE l.lease_id=? AND l.node_id=? AND l.operation='GB_SEND+ONVIF_PULL' AND l.releasable_before=-1
                       AND p.attempt_id=? AND p.leg='LOWER' AND p.released=0)
                """ : """
                 AND EXISTS (SELECT 1 FROM tb_regional_media_lease
                     WHERE lease_id=? AND node_id=? AND operation='GB_SEND+ONVIF_PULL' AND releasable_before=0)
                """;
            try (PreparedStatement stmt = conn.prepareStatement("""
                UPDATE tb_cascade_media_lifecycle SET phase=?, revision=revision+1
                WHERE attempt_id=? AND leg=? AND owner_epoch=? AND phase=? AND revision=?
                    AND EXISTS (SELECT 1 FROM tb_cascade_attempt_fence WHERE
                """ + bindingPredicate(binding) + ")"
                + (confirmPin ? pin : ""))) {
                stmt.setString(1, to.name());
                stmt.setString(2, binding.attemptId().toString());
                stmt.setString(3, binding.leg().name());
                stmt.setString(4, binding.ownerEpoch().toString());
                stmt.setString(5, from.name());
                stmt.setLong(6, revision);
                bindIdentity(stmt, binding, 7);
                if (confirmPin) {
                    stmt.setString(18, binding.leaseId());
                    stmt.setString(19, binding.nodeId());
                    if (paired) stmt.setString(20, binding.attemptId().toString());
                }
                boolean applied = stmt.executeUpdate() == 1;
                conn.commit();
                return applied;
            } catch (SQLException | RuntimeException failure) {
                try {
                    conn.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    private static String bindingPredicate(Binding binding) {
        return IDENTITY + (binding.leg() == Leg.LOWER ? " AND lease_id=?" : " AND lease_id IS NULL");
    }

    private static void bindIdentity(PreparedStatement stmt, Binding b) throws SQLException {
        bindIdentity(stmt, b, 1);
    }

    private static void bindIdentity(PreparedStatement stmt, Binding b, int offset) throws SQLException {
        stmt.setString(offset, b.attemptId().toString());
        stmt.setString(offset + 1, b.leg().name());
        stmt.setString(offset + 2, b.ownerEpoch().toString());
        stmt.setString(offset + 3, b.siteId());
        stmt.setString(offset + 4, b.peerId());
        stmt.setString(offset + 5, b.nodeId());
        stmt.setString(offset + 6, b.nodeEpoch());
        stmt.setString(offset + 7, b.vhost());
        stmt.setString(offset + 8, b.app());
        stmt.setString(offset + 9, b.streamId());
        if (b.leg() == Leg.LOWER) {
            stmt.setString(offset + 10, b.leaseId());
        }
    }

    private static void requireOne(int updated) throws SQLException {
        if (updated != 1) {
            throw new SQLException("Managed staging identity mismatch; abort reservation");
        }
    }
}
