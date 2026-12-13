package io.github.lunasaw.voglander.web.api.business.runtime;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Site-wide, typed, opt-in setting definitions. Never stores API keys or launch credentials. */
@Repository
public class RuntimeSettingsStore {
    public enum Definition {
        PROTOCOL_LAB_ENABLED("protocolLabEnabled"),
        PYTHON_PLUGIN_MANAGEMENT_ENABLED("pythonPluginManagementEnabled");
        private final String id;
        Definition(String id) { this.id = id; }
        public String id() { return id; }
    }

    private final JdbcTemplate jdbc;

    public RuntimeSettingsStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Value(boolean enabled, long version, Instant updatedAt) {}

    public Optional<Value> read(Definition definition) {
        List<Value> rows = jdbc.query("""
            SELECT boolean_value, revision, updated_epoch_ms FROM tb_business_setting_kv
              WHERE setting_key = ?
            """, (rs, i) -> {
                int value = rs.getInt(1);
                long revision = rs.getLong(2);
                if ((value != 0 && value != 1) || revision <= 0) {
                    throw new IllegalStateException("Invalid typed setting row");
                }
                return new Value(value == 1, revision, Instant.ofEpochMilli(rs.getLong(3)));
            }, definition.id());
        return rows.stream().findFirst();
    }

    public Optional<Value> compareAndSet(Definition definition, boolean enabled, long expectedVersion) {
        long at = System.currentTimeMillis();
        int value = enabled ? 1 : 0;
        if (expectedVersion == 0) {
            try {
                jdbc.update("""
                    INSERT INTO tb_business_setting_kv(setting_key, boolean_value, revision, updated_epoch_ms)
                    VALUES (?, ?, 1, ?)
                    """, definition.id(), value, at);
            } catch (DuplicateKeyException alreadyWritten) {
                return Optional.empty();
            }
        } else {
            if (expectedVersion < 0 || expectedVersion == Long.MAX_VALUE) throw new IllegalArgumentException("Invalid version");
            if (jdbc.update("""
                UPDATE tb_business_setting_kv SET boolean_value = ?, revision = revision + 1, updated_epoch_ms = ?
                  WHERE setting_key = ? AND revision = ?
                """, value, at, definition.id(), expectedVersion) != 1) return Optional.empty();
        }
        return Optional.of(new Value(enabled, expectedVersion + 1, Instant.ofEpochMilli(at)));
    }
}
