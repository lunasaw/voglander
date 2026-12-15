package io.github.lunasaw.voglander.repository.vision;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(prefix = "voglander.vision-plugins", name = {"enabled", "intake.enabled"}, havingValue = "true")
public class VisionPluginIntakeStore {
    private final JdbcTemplate jdbc;

    public VisionPluginIntakeStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Row(String ticket, String state, long compressedBytes, String zipSha256, Long acceptedUntilEpochMs,
        String manifest, String pluginId, String version, String profiles) {}

    /** The site/slot primary key arbitrates claims. A failed insert is retryable only for an occupied slot. */
    public boolean claim(String site, int slot, String ticket, long length, long createdAt) {
        try {
            jdbc.update("""
                INSERT INTO tb_vision_plugin_intake (site_key,slot,ticket,intake_state,compressed_bytes,created_epoch_ms)
                VALUES (?,?,?,'RECEIVING',?,?)
                """, site, slot, ticket, length, createdAt);
            return true;
        } catch (DataAccessException failure) {
            // Keep the read outside a failed PostgreSQL transaction. Driver exception types differ across dialects.
            Integer occupied = jdbc.queryForObject(
                "SELECT COUNT(*) FROM tb_vision_plugin_intake WHERE site_key=? AND slot=?", Integer.class, site, slot);
            if (occupied == null || occupied == 0) throw failure;
            return false;
        }
    }

    public boolean quarantine(String site, String ticket, String sha) {
        return jdbc.update("""
            UPDATE tb_vision_plugin_intake SET intake_state='QUARANTINED',zip_sha256=?
            WHERE site_key=? AND ticket=? AND intake_state='RECEIVING'
            """, sha, site, ticket) == 1;
    }

    public boolean accept(String site, String ticket, String sha, String manifest, String pluginId, String version,
        String profiles, long validUntil) {
        return jdbc.update("""
            UPDATE tb_vision_plugin_intake SET intake_state='ACCEPTED',manifest_sha256=?,plugin_id=?,plugin_version=?,
              runtime_profiles=?,receipt_until_ms=? WHERE site_key=? AND ticket=? AND intake_state='QUARANTINED' AND zip_sha256=?
            """, manifest, pluginId, version, profiles, validUntil, site, ticket, sha) == 1;
    }

    public void abortReceiving(String site, String ticket) {
        jdbc.update("DELETE FROM tb_vision_plugin_intake WHERE site_key=? AND ticket=? AND intake_state='RECEIVING'",
            site, ticket);
    }

    public Optional<Row> byTicket(String site, String ticket) {
        return jdbc.query("""
            SELECT ticket,intake_state,compressed_bytes,zip_sha256,receipt_until_ms,manifest_sha256,
                   plugin_id,plugin_version,runtime_profiles FROM tb_vision_plugin_intake WHERE site_key=? AND ticket=?
            """, (rs, i) -> new Row(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4), nullableLong(rs, 5),
            rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)), site, ticket).stream().findFirst();
    }

    private static Long nullableLong(ResultSet rs, int column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
