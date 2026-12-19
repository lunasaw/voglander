package io.github.lunasaw.voglander.repository.cluster;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** Conditional writes and lease projections share the caller's transaction and its singleton writer lock. */
@Repository
@DependsOn("sqliteRegionalMediaSchemaMigrator")
public class RegionalMediaRepository {
    // A managed combined reservation is pinned at -1 until a paired terminal CAS.
    // Keep the ordinary path independent of the optional cascade schema on older databases.
    private static final String UNMANAGED = " AND (releasable_before<>-1 OR operation<>'GB_SEND+ONVIF_PULL')";

    private static final String SELECT_LEASE = "SELECT lease_id,device_id,node_id,region,operation,reason,created_at "
        + "FROM tb_regional_media_lease ";
    private static final RowMapper<LeaseRow> LEASE = (rs, i) -> new LeaseRow(rs.getString(1), rs.getString(2),
        rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), Instant.ofEpochMilli(rs.getLong(7)));

    private final JdbcTemplate jdbc;

    public RegionalMediaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record LeaseRow(String leaseId, String deviceId, String nodeId, String region, String operation,
        String reason, Instant createdAt) {}
    public record AuditRow(long revision, String operator, Instant changedAt, String summary) {}

    public Optional<String> policyBody() {
        try {
            return jdbc.query("SELECT body FROM tb_regional_media_policy WHERE id = 1",
                (rs, i) -> rs.getString(1)).stream().findFirst();
        } catch (BadSqlGrammarException ex) {
            // Only an unmigrated PostgreSQL or MySQL site may fall back to legacy dispatch.
            SQLException cause = ex.getSQLException();
            if (cause != null && ("42P01".equals(cause.getSQLState()) || "42S02".equals(cause.getSQLState()))) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    public boolean incrementEpoch() {
        return jdbc.update("UPDATE tb_regional_media_policy SET epoch=epoch+1 WHERE id=1") == 1;
    }

    public boolean replacePolicy(long expectedRevision, long nextRevision, String body) {
        return jdbc.update("UPDATE tb_regional_media_policy SET revision=?, body=? WHERE id=1 AND revision=?",
            nextRevision, body, expectedRevision) == 1;
    }

    public void appendAudit(long revision, String operator, long changedAt, String summary) {
        jdbc.update("INSERT INTO tb_regional_media_audit(revision, operator_id, changed_at, summary) VALUES (?,?,?,?)",
            revision, operator, changedAt, summary);
    }

    public List<AuditRow> audit(int limit) {
        return jdbc.query("SELECT revision,operator_id,changed_at,summary FROM tb_regional_media_audit ORDER BY revision DESC LIMIT ?",
            (rs, i) -> new AuditRow(rs.getLong(1), rs.getString(2), Instant.ofEpochMilli(rs.getLong(3)), rs.getString(4)), limit);
    }

    public List<String> leasedRegions() {
        return jdbc.queryForList("SELECT DISTINCT region FROM tb_regional_media_lease", String.class);
    }

    public List<LeaseRow> allocations(int limit) {
        return jdbc.query(SELECT_LEASE + "ORDER BY created_at DESC LIMIT ?", LEASE, limit);
    }

    public List<LeaseRow> manualPreviewsBefore(long cutoff, String after, int limit) {
        return jdbc.query(SELECT_LEASE + "WHERE operation='ONVIF_PULL' AND lease_id LIKE 'onvif:%' "
            + "AND releasable_before=0 AND created_at<=? AND lease_id>? ORDER BY lease_id LIMIT ?", LEASE, cutoff, after, limit);
    }

    public boolean releaseAbsentManualPreview(LeaseRow row) {
        return jdbc.update("DELETE FROM tb_regional_media_lease WHERE lease_id=? AND node_id=? AND created_at=? "
                + "AND device_id=? AND operation='ONVIF_PULL' AND releasable_before=0",
            row.leaseId(), row.nodeId(), row.createdAt().toEpochMilli(), row.deviceId()) == 1;
    }

    public Map<String, Integer> counts() {
        var rows = jdbc.query("SELECT node_id, COUNT(*) FROM tb_regional_media_lease GROUP BY node_id",
            (rs, i) -> Map.entry(rs.getString(1), rs.getInt(2)));
        return rows.stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public void claim(LeaseRow row, long stalePendingAt) {
        jdbc.update("INSERT INTO tb_regional_media_lease(lease_id,device_id,node_id,region,operation,reason,created_at,releasable_before) VALUES (?,?,?,?,?,?,?,?)",
            row.leaseId(), row.deviceId(), row.nodeId(), row.region(), row.operation(), row.reason(),
            row.createdAt().toEpochMilli(), stalePendingAt);
    }

    public boolean activate(String leaseId) {
        return jdbc.update("UPDATE tb_regional_media_lease SET releasable_before=0 WHERE lease_id=?" + UNMANAGED, leaseId) == 1;
    }

    public void clearStalePending(long now) {
        jdbc.update("DELETE FROM tb_regional_media_lease WHERE releasable_before>0 AND releasable_before<? "
            + "AND NOT EXISTS (SELECT 1 FROM tb_media_session WHERE stream_id=tb_regional_media_lease.lease_id AND extend LIKE ?)",
            now, "{\"liveEstablishmentRecovery\":%");
    }

    /** Guard the shared stream lease against a worker delayed past a successor's admission. */
    public void releaseEstablishment(String leaseId, long ownerId, String recoveryState) {
        jdbc.update("DELETE FROM tb_regional_media_lease WHERE lease_id=?" + UNMANAGED + " AND EXISTS "
            + "(SELECT 1 FROM tb_media_session WHERE id=? AND stream_id=? AND extend=?)",
            leaseId, ownerId, leaseId, recoveryState);
    }

    public void release(String leaseId) {
        jdbc.update("DELETE FROM tb_regional_media_lease WHERE lease_id=?" + UNMANAGED, leaseId);
    }
}
