package io.github.lunasaw.voglander.repository.onvif;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import org.postgresql.util.PSQLException;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Keeps registration, asset and optional credential-table SQL together. The registration workflow uses exact
 * affected-row counts and supports databases where the credential table has yet to be created.
 */
@Repository
public class OnvifDeviceStore {
    private static final String SELECT_REGISTRATION =
        "SELECT id, label, server_id, endpoint FROM tb_onvif_device";
    private static final RowMapper<RegistrationRow> REGISTRATION_MAPPER = (rs, rowNumber) ->
        new RegistrationRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4));

    private final JdbcTemplate jdbc;

    public OnvifDeviceStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record RegistrationRow(String id, String label, String serverId, String endpoint) {}

    public RegistrationRow find(String node, String endpoint) {
        return jdbc.query(SELECT_REGISTRATION + " WHERE server_id = ? AND endpoint = ?",
            REGISTRATION_MAPPER, node, endpoint).stream().findFirst().orElse(null);
    }

    public List<RegistrationRow> list() {
        return jdbc.query(SELECT_REGISTRATION + " ORDER BY label, id", REGISTRATION_MAPPER);
    }

    public RegistrationRow get(String id) {
        return jdbc.query(SELECT_REGISTRATION + " WHERE id = ?", REGISTRATION_MAPPER, id)
            .stream().findFirst().orElse(null);
    }

    static String writeLock(JdbcTemplate jdbc) {
        return jdbc.execute((ConnectionCallback<String>) connection ->
            "SQLite".equals(connection.getMetaData().getDatabaseProductName()) ? "" : " FOR UPDATE");
    }

    /** Lock the camera before the linked asset and its event registration. */
    public RegistrationRow lockRegistration(String id) {
        String lock = writeLock(jdbc);
        if (lock.isEmpty()) {
            jdbc.update("UPDATE tb_onvif_device SET id = id WHERE 1 = 0");
        }
        return jdbc.query(SELECT_REGISTRATION + " WHERE id = ?" + lock, REGISTRATION_MAPPER, id)
            .stream().findFirst().orElse(null);
    }

    public record AlarmSource(RegistrationRow registration, String deviceId, int type, String node, String host,
                              int port) {}

    /** 先锁登记再锁资产。必须是事务的第一次读取，以免 MySQL 在等待另一会话前建立旧快照。 */
    public AlarmSource lockAlarmSource(String cameraId, String deviceId) {
        return jdbc.execute((ConnectionCallback<AlarmSource>) connection -> {
            if (connection.getAutoCommit()) throw new SQLException("ONVIF alarm requires a transaction");
            boolean sqlite = "SQLite".equals(connection.getMetaData().getDatabaseProductName());
            if (sqlite) {
                // 与 DeviceRegistrationStore 相同，保留写锁而不更新行，避免延迟事务读后升级。
                try (var statement = connection.createStatement()) {
                    statement.executeUpdate("UPDATE tb_onvif_device SET id = id WHERE 1 = 0");
                }
            }
            String lock = sqlite ? "" : " FOR UPDATE";
            var registrations = jdbc.query(SELECT_REGISTRATION + " WHERE id = ?" + lock, REGISTRATION_MAPPER, cameraId);
            if (registrations.size() != 1) return null;
            var assets = jdbc.query("SELECT device_id, type, server_ip, ip, port FROM tb_device WHERE device_id = ?" + lock,
                (rs, n) -> new AlarmSource(registrations.get(0), rs.getString(1), rs.getInt(2), rs.getString(3),
                    rs.getString(4), rs.getInt(5)), deviceId);
            return assets.size() == 1 ? assets.get(0) : null;
        });
    }

    public String assetMetadata(String deviceId, int type) {
        var values = jdbc.query("SELECT extend FROM tb_device WHERE device_id = ? AND type = ?",
            (rs, rowNumber) -> rs.getString(1), deviceId, type);
        return values.isEmpty() ? null : values.get(0);
    }

    public Long findAssetId(String deviceId, int type) {
        return jdbc.query("SELECT id FROM tb_device WHERE device_id = ? AND type = ?",
            (rs, rowNumber) -> rs.getLong(1), deviceId, type).stream().findFirst().orElse(null);
    }

    public void insertAsset(String deviceId, int type, String label, String host, int port, String node, String extend) {
        // PostgreSQL 通用设备写先持有登记表的 SHARE 锁。提前取得登记 INSERT 所需的表锁，
        // 使两条路径都先锁登记再锁资产，同时保留资产先插入的约束、触发器与错误顺序。
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                if ("PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
                    try (var statement = connection.createStatement()) {
                        statement.execute("LOCK TABLE tb_onvif_device IN ROW EXCLUSIVE MODE");
                    }
                }
                return null;
            });
        }
        jdbc.update("""
            INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip, extend)
            VALUES (?, ?, 0, ?, ?, ?, ?, ?)
            """, deviceId, type, label, host, port, node, extend);
    }

    public void insertRegistration(String id, String label, String node, String endpoint) {
        writeRegistration(id, node, endpoint,
            "INSERT INTO tb_onvif_device (id, label, server_id, endpoint) VALUES (?, ?, ?, ?)",
            id, label, node, endpoint);
    }

    public int updateRegistration(String id, String label, String node, String endpoint) {
        return writeRegistration(id, node, endpoint,
            "UPDATE tb_onvif_device SET label = ?, server_id = ?, endpoint = ? WHERE id = ?",
            label, node, endpoint, id);
    }

    private int writeRegistration(String id, String node, String endpoint, String sql, Object... args) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) return jdbc.update(sql, args);
        return jdbc.execute((ConnectionCallback<Integer>) connection -> {
            // PostgreSQL cannot read after a failed statement until we roll back to this savepoint.
            var point = connection.setSavepoint();
            int affected;
            try {
                affected = jdbc.update(sql, args);
            } catch (DataAccessException failure) {
                if (!(failure.getMostSpecificCause() instanceof SQLException cause) || !uniqueViolation(cause)) {
                    throw failure;
                }
                EndpointEvidence evidence;
                try {
                    connection.rollback(point);
                    evidence = endpointEvidence(connection, id, node, endpoint, cause);
                } catch (SQLException | DataAccessException evidenceFailure) {
                    failure.addSuppressed(evidenceFailure);
                    throw failure;
                }
                if (evidence == EndpointEvidence.OCCUPIED) throw new EndpointConflict(failure);
                if (evidence == EndpointEvidence.RECHECK) throw new EndpointRecheck(id, node, endpoint, failure);
                throw failure;
            }
            connection.releaseSavepoint(point);
            return affected;
        });
    }

    private enum EndpointEvidence { OCCUPIED, RECHECK, NONE }

    // The error code alone cannot distinguish a different unique index or an edit of the current row.
    private EndpointEvidence endpointEvidence(Connection connection, String id, String node, String endpoint,
                                              SQLException cause) throws SQLException {
        String lookup = "SELECT id FROM tb_onvif_device WHERE server_id = ? AND endpoint = ? AND id <> ?";
        // Use a current read on MySQL. The original consistent snapshot can predate the winner.
        if (cause.getErrorCode() == 1062) lookup += " LOCK IN SHARE MODE";
        boolean occupied = !jdbc.queryForList(lookup, String.class, node, endpoint, id).isEmpty();
        if (!"23505".equals(cause.getSQLState())) return occupied ? EndpointEvidence.OCCUPIED : EndpointEvidence.NONE;
        if (!(cause instanceof PSQLException pg)) return EndpointEvidence.NONE;

        var error = pg.getServerErrorMessage();
        if (error == null || !"tb_onvif_device".equals(error.getTable())
            || error.getSchema() == null || error.getConstraint() == null) return EndpointEvidence.NONE;

        // A trigger may have failed on a different relation. Resolve the reported index against
        // the same search path as the write, even when another camera is already visible.
        var indexes = jdbc.queryForList("""
            SELECT i.indexrelid
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class k ON k.oid = i.indexrelid
            JOIN pg_catalog.pg_namespace n ON n.oid = k.relnamespace
            WHERE i.indrelid = pg_catalog.to_regclass('tb_onvif_device')
              AND i.indisunique AND i.indisvalid AND n.nspname = ? AND k.relname = ?
            """, Long.class, error.getSchema(), error.getConstraint());
        if (indexes.size() != 1) return EndpointEvidence.NONE;
        if (occupied) return EndpointEvidence.OCCUPIED;

        // Even the endpoint index can be hit by a trigger writing another address.
        // With a stale snapshot, verify the requested key in a fresh read after rollback.
        int level = connection.getTransactionIsolation();
        return level == Connection.TRANSACTION_REPEATABLE_READ || level == Connection.TRANSACTION_SERIALIZABLE
            ? EndpointEvidence.RECHECK : EndpointEvidence.NONE;
    }

    private static boolean uniqueViolation(SQLException error) {
        if (error instanceof SQLiteException sqlite) {
            return sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE;
        }
        return "23505".equals(error.getSQLState())
            || ("23000".equals(error.getSQLState()) && error.getErrorCode() == 1062);
    }

    // Carry the exact attempted key out of the failed transaction. No second connection is needed here.
    public static final class EndpointRecheck extends DuplicateKeyException {
        private final String cameraId;
        private final String node;
        private final String endpoint;

        private EndpointRecheck(String cameraId, String node, String endpoint, DataAccessException cause) {
            super("ONVIF endpoint ownership unresolved", cause);
            this.cameraId = cameraId;
            this.node = node;
            this.endpoint = endpoint;
        }

        public String cameraId() { return cameraId; }
        public String node() { return node; }
        public String endpoint() { return endpoint; }
    }

    public static final class EndpointConflict extends DuplicateKeyException {
        private EndpointConflict(DataAccessException cause) {
            super("ONVIF endpoint already registered", cause);
        }
    }

    public int updateAsset(String deviceId, int type, String label, String host, int port, String node, String extend) {
        return jdbc.update("""
            UPDATE tb_device SET name = ?, ip = ?, port = ?, server_ip = ?, extend = ?, update_time = CURRENT_TIMESTAMP
            WHERE device_id = ? AND type = ?
            """, label, host, port, node, extend, deviceId, type);
    }

    public int deleteRegistration(String id) {
        return jdbc.update("DELETE FROM tb_onvif_device WHERE id = ?", id);
    }

    public boolean hasTrustTable() {
        return hasTrustTable(jdbc);
    }

    static boolean hasTrustTable(JdbcTemplate jdbc) {
        return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection -> {
            String table = "tb_onvif_credential_trust";
            String schema = connection.getSchema();
            try (var tables = connection.getMetaData().getTables(connection.getCatalog(), schema, table,
                new String[] {"TABLE"})) {
                // JDBC treats underscores in table and schema patterns as wildcards.
                while (tables.next()) {
                    if (table.equalsIgnoreCase(tables.getString("TABLE_NAME"))
                        && (schema == null || schema.equals(tables.getString("TABLE_SCHEM")))) {
                        return true;
                    }
                }
                return false;
            }
        }));
    }

    public void deleteTrust(String id) {
        jdbc.update("DELETE FROM tb_onvif_credential_trust WHERE camera_id = ?", id);
    }

    public int deleteAsset(String deviceId, int type) {
        return jdbc.update("DELETE FROM tb_device WHERE device_id = ? AND type = ?", deviceId, type);
    }
}
