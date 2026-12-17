package io.github.lunasaw.voglander.repository.onvif;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Stores the singleton ONVIF site policy. The dedicated store preserves the atomic revision predicate and
 * the readback that classifies concurrent first writes across JDBC drivers.
 */
@Repository
public class OnvifNetworkSettingsStore {
    private final JdbcTemplate jdbc;

    public OnvifNetworkSettingsStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Value(List<String> ranges, boolean discovery, long version, Instant updatedAt) {}

    public Optional<Value> read() {
        return jdbc.query("""
            SELECT allowed_subnets, discovery_enabled, revision, updated_epoch_ms
            FROM tb_onvif_network_setting WHERE id = 1
            """, (rs, row) -> {
                String raw = rs.getString(1);
                return new Value(raw.isEmpty() ? List.of() : Arrays.asList(raw.split(",", -1)),
                    rs.getInt(2) == 1, rs.getLong(3), Instant.ofEpochMilli(rs.getLong(4)));
            }).stream().findFirst();
    }

    public Optional<Value> save(List<String> ranges, boolean discovery, long expected) {
        String raw = String.join(",", ranges);
        Instant now = Instant.ofEpochMilli(System.currentTimeMillis());
        int enabled = discovery ? 1 : 0;
        if (expected == 0) {
            try {
                jdbc.update("""
                    INSERT INTO tb_onvif_network_setting(id, allowed_subnets, discovery_enabled, revision, updated_epoch_ms)
                    VALUES (1, ?, ?, 1, ?)
                    """, raw, enabled, now.toEpochMilli());
            } catch (DataAccessException writeFailure) {
                // SQLite and server JDBC drivers translate unique conflicts differently.
                if (read().isEmpty()) throw writeFailure;
                return Optional.empty();
            }
        } else if (jdbc.update("""
            UPDATE tb_onvif_network_setting SET allowed_subnets = ?, discovery_enabled = ?, revision = revision + 1,
              updated_epoch_ms = ? WHERE id = 1 AND revision = ?
            """, raw, enabled, now.toEpochMilli(), expected) != 1) {
            return Optional.empty();
        }
        return Optional.of(new Value(ranges, discovery, expected + 1, now));
    }
}
