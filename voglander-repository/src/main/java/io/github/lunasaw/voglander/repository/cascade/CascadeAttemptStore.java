package io.github.lunasaw.voglander.repository.cascade;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

/**
 * Durable, append-only cascade identity binding. Not a media-stop, authorization,
 * or lease-recovery service. No production caller is registered in this change.
 */
public final class CascadeAttemptStore {
    private static final String COLUMNS = "attempt_id, leg, site_id, peer_id, owner_epoch, node_id, node_epoch, "
        + "media_vhost, media_app, stream_id, lease_id";
    private final DataSource dataSource;

    public enum Leg { UPPER, LOWER }

    public record Binding(UUID attemptId, Leg leg, String siteId, String peerId, UUID ownerEpoch, String nodeId,
                          String nodeEpoch, String vhost, String app, String streamId, String leaseId) {
        public Binding {
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(leg, "leg");
            Objects.requireNonNull(ownerEpoch, "ownerEpoch");
            check(siteId, 128);
            check(peerId, 128);
            check(nodeId, 128);
            check(nodeEpoch, 128);
            check(vhost, 128);
            check(app, 128);
            check(streamId, 192);
            if (siteId.equals(peerId) || (leg == Leg.UPPER && leaseId != null)) {
                throw new IllegalArgumentException("Inconsistent cascade leg");
            }
            if (leg == Leg.LOWER) {
                check(leaseId, 160);
            }
        }
    }

    public record Snapshot(Binding binding, long revision) {}

    public CascadeAttemptStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);
    }

    /** Use an existing transaction when binding needs to be atomic with reservation. */
    public void bind(Connection connection, Binding binding) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(
            "INSERT INTO tb_cascade_attempt_fence (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            bindIdentity(stmt, 1, binding);
            stmt.setString(11, binding.leaseId());
            stmt.executeUpdate();
        }
    }

    public void bind(Binding binding) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            bind(conn, binding);
        }
    }

    public Optional<Snapshot> find(UUID attemptId, Leg leg) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT " + COLUMNS
                 + ", revision FROM tb_cascade_attempt_fence WHERE attempt_id=? AND leg=?")) {
            stmt.setString(1, attemptId.toString());
            stmt.setString(2, leg.name());
            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Snapshot(new Binding(attemptId, leg, rs.getString("site_id"),
                    rs.getString("peer_id"), UUID.fromString(rs.getString("owner_epoch")), rs.getString("node_id"),
                    rs.getString("node_epoch"), rs.getString("media_vhost"), rs.getString("media_app"),
                    rs.getString("stream_id"), rs.getString("lease_id")), rs.getLong("revision")));
            }
        }
    }

    /** Revision CAS; a successful CAS does not grant permission to start media or reclaim a lease. */
    public boolean advance(Connection conn, Binding binding, long expectedRevision) throws SQLException {
        if (expectedRevision < 0 || expectedRevision == Long.MAX_VALUE) {
            return false;
        }
        boolean lower = binding.leg() == Leg.LOWER;
        try (PreparedStatement stmt = conn.prepareStatement(
            "UPDATE tb_cascade_attempt_fence SET revision=revision+1 WHERE attempt_id=? AND leg=?"
                + " AND site_id=? AND peer_id=? AND owner_epoch=? AND node_id=? AND node_epoch=?"
                + " AND media_vhost=? AND media_app=? AND stream_id=? AND revision=?"
                + (lower ? " AND lease_id=?" : " AND lease_id IS NULL"))) {
            bindIdentity(stmt, 1, binding);
            stmt.setLong(11, expectedRevision);
            if (lower) {
                stmt.setString(12, binding.leaseId());
            }
            return stmt.executeUpdate() == 1;
        }
    }

    public boolean advance(Binding binding, long expectedRevision) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            return advance(conn, binding, expectedRevision);
        }
    }

    private static void bindIdentity(PreparedStatement stmt, int offset, Binding b) throws SQLException {
        stmt.setString(offset, b.attemptId().toString());
        stmt.setString(offset + 1, b.leg().name());
        stmt.setString(offset + 2, b.siteId());
        stmt.setString(offset + 3, b.peerId());
        stmt.setString(offset + 4, b.ownerEpoch().toString());
        stmt.setString(offset + 5, b.nodeId());
        stmt.setString(offset + 6, b.nodeEpoch());
        stmt.setString(offset + 7, b.vhost());
        stmt.setString(offset + 8, b.app());
        stmt.setString(offset + 9, b.streamId());
    }

    private static void check(String value, int max) {
        if (value == null || value.isBlank() || !value.equals(value.strip()) || value.length() > max
            || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid cascade binding value");
        }
    }
}
