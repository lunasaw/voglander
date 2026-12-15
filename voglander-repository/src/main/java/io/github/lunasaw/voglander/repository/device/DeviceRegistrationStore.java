package io.github.lunasaw.voglander.repository.device;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 按登记生成完整资产键，与当前主键对应的设备和拟写入键作等值比较。 */
@Repository
public class DeviceRegistrationStore {
    // 兼容旧版 SQLite 的参数上限，每批仅回传是否命中。
    private static final int CHUNK = 400;
    private final JdbcTemplate jdbc;

    public DeviceRegistrationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Asset(long id, String deviceId, String extend) {}

    public record LockedAssets(boolean registered, List<Asset> rows) {}

    /** 在原事务连接上核对驱动报告。锁等待超时、仅状态码相同或库类型未知时都不能重试。 */
    public boolean mysqlDeadlock(RuntimeException failure) {
        if (!(NestedExceptionUtils.getMostSpecificCause(failure) instanceof SQLException sql)
            || sql.getErrorCode() != 1213 || !"40001".equals(sql.getSQLState())) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "MySQL".equals(connection.getMetaData().getDatabaseProductName())));
        } catch (RuntimeException checkFailure) {
            failure.addSuppressed(checkFailure);
            return false;
        }
    }

    public boolean hasRegistration(List<String> keys) {
        if (keys.isEmpty()) {
            return false;
        }
        return jdbc.execute((ConnectionCallback<Boolean>) connection -> {
            String product = connection.getMetaData().getDatabaseProductName();
            return hasRegistrationTable(connection, product) && matches(connection, product, keys, false);
        });
    }

    public record CascadeAssociation(Integer deviceType, String registration, String channelRegistration,
                                     boolean ownedChannel, boolean foreignChannel) {}

    /** Read current device and channel ownership together, bypassing cached device metadata. */
    public CascadeAssociation cascadeAssociation(String deviceId, String channelId) {
        return jdbc.execute((ConnectionCallback<CascadeAssociation>) connection -> {
            String product = connection.getMetaData().getDatabaseProductName();
            boolean registry = hasRegistrationTable(connection, product);
            String registration = registry ? "r.id, c.id" : "NULL, NULL";
            String joins = registry
                ? " LEFT JOIN tb_onvif_device r ON " + assetKey(product, "r") + " = ?"
                    + " LEFT JOIN tb_onvif_device c ON " + assetKey(product, "c") + " = ?"
                : "";
            String query = """
                SELECT d.device_id, d.type, %s,
                       EXISTS (SELECT 1 FROM tb_device_channel x WHERE x.device_id = ? AND x.channel_id = ?),
                       EXISTS (SELECT 1 FROM tb_device_channel x WHERE x.channel_id = ?)
                  FROM (SELECT 1) seed
                  LEFT JOIN tb_device d ON d.device_id = ?
                """.formatted(registration) + joins;
            try (var statement = connection.prepareStatement(query)) {
                statement.setString(1, deviceId);
                statement.setString(2, channelId);
                statement.setString(3, channelId);
                statement.setString(4, deviceId);
                if (registry) {
                    statement.setString(5, deviceId);
                    statement.setString(6, channelId);
                }
                try (var result = statement.executeQuery()) {
                    if (!result.next()) throw new SQLException("Cascade association query returned no row");
                    Integer type = deviceId != null && deviceId.equals(result.getString(1))
                        ? result.getObject(2, Integer.class) : null;
                    boolean owned = result.getBoolean(5);
                    var association = new CascadeAssociation(type, result.getString(3), result.getString(4),
                        owned, !owned && result.getBoolean(6));
                    if (result.next()) throw new SQLException("Cascade association is ambiguous");
                    return association;
                }
            }
        });
    }

    private static String assetKey(String product, String alias) {
        return "MySQL".equals(product)
            ? "CONCAT('onvif-', CONVERT(" + alias + ".id USING utf8mb4)) COLLATE utf8mb4_bin"
            : "('onvif-' || " + alias + ".id)";
    }

    /** 与实际写操作共用事务。按主键重取当前资产，登记检查涵盖旧键和所有拟写键。 */
    public LockedAssets lockForWrite(List<Long> ids, List<String> targets) {
        if (ids.isEmpty() && targets.isEmpty()) {
            return new LockedAssets(false, List.of());
        }
        return jdbc.execute((ConnectionCallback<LockedAssets>) connection -> {
            if (connection.getAutoCommit()) {
                throw new SQLException("Device ownership check requires a write transaction");
            }
            String product = connection.getMetaData().getDatabaseProductName();
            boolean sqlite = "SQLite".equals(product);
            if (sqlite) {
                // 在首次读取前让 Spring 的延迟事务取得写保留锁，不修改行、不触发逐行触发器。
                try (var statement = connection.createStatement()) {
                    statement.executeUpdate("UPDATE tb_device SET id = id WHERE 1 = 0");
                }
            }
            boolean registry = hasRegistrationTable(connection, product);
            if (registry && "PostgreSQL".equals(product)) {
                // PostgreSQL 的行锁不覆盖尚不存在的登记，阻止登记在检查和写入之间提交。
                try (var statement = connection.createStatement()) {
                    statement.execute("LOCK TABLE tb_onvif_device IN SHARE MODE");
                }
            }
            List<Asset> rows = new ArrayList<>();
            for (int start = 0; start < ids.size(); start += CHUNK) {
                List<Long> batch = ids.subList(start, Math.min(start + CHUNK, ids.size()));
                String query = "SELECT id, device_id, extend FROM tb_device WHERE id IN (" + bindings(batch)
                    + ") ORDER BY id" + (sqlite ? "" : " FOR UPDATE");
                try (var statement = connection.prepareStatement(query)) {
                    int index = 1;
                    for (Long id : batch) {
                        statement.setLong(index++, id);
                    }
                    try (var result = statement.executeQuery()) {
                        while (result.next()) {
                            rows.add(new Asset(result.getLong(1), result.getString(2), result.getString(3)));
                        }
                    }
                }
            }
            if (registry && "MySQL".equals(product)) {
                lockTargets(connection, targets);
            }
            List<String> keys = new ArrayList<>(targets);
            rows.forEach(row -> keys.add(row.deviceId()));
            return new LockedAssets(registry && matches(connection, product, keys, true), rows);
        });
    }

    // InnoDB 的登记新增先写资产。先等待同键的未提交资产，再取登记范围共享锁，避免双方互等。
    private static void lockTargets(Connection connection, List<String> targets) throws SQLException {
        List<String> ordered = targets.stream().distinct().sorted().toList();
        for (int start = 0; start < ordered.size(); start += CHUNK) {
            List<String> batch = ordered.subList(start, Math.min(start + CHUNK, ordered.size()));
            String query = "SELECT id FROM tb_device WHERE device_id IN (" + bindings(batch)
                + ") ORDER BY device_id FOR UPDATE";
            try (var statement = connection.prepareStatement(query)) {
                int index = 1;
                for (String key : batch) {
                    statement.setString(index++, key);
                }
                statement.executeQuery().close();
            }
        }
    }

    private static String bindings(List<?> values) {
        return String.join(",", Collections.nCopies(values.size(), "?"));
    }

    private static boolean matches(Connection connection, String product, List<String> keys, boolean lock)
        throws SQLException {
        // MySQL 的登记列可使用库默认排序规则，资产唯一键按 tb_device.device_id 的 utf8mb4_bin 比较。
        boolean mysql = "MySQL".equals(product);
        String asset = assetKey(product, "o");
        // InnoDB 锁定读使用当前版本，默认可重复读下也保护未命中的登记范围。
        String suffix = mysql && lock ? " LOCK IN SHARE MODE" : "";
        for (int start = 0; start < keys.size(); start += CHUNK) {
            List<String> batch = keys.subList(start, Math.min(start + CHUNK, keys.size()));
            String query = "SELECT 1 FROM tb_onvif_device o WHERE " + asset + " IN (" + bindings(batch) + ") LIMIT 1" + suffix;
            try (var statement = connection.prepareStatement(query)) {
                int index = 1;
                for (String key : batch) {
                    statement.setString(index++, key);
                }
                try (var result = statement.executeQuery()) {
                    if (result.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // 仅明确缺表的旧库没有登记。权限、列缺失、连接故障等必须中断写入。
    private static boolean hasRegistrationTable(Connection connection, String product) throws SQLException {
        try (var statement = connection.createStatement()) {
            if ("MySQL".equals(product)) {
                try (var ignored = statement.executeQuery("SELECT id FROM tb_onvif_device LIMIT 0")) {
                    return true;
                } catch (SQLException failure) {
                    if (failure.getErrorCode() == 1146 && "42S02".equals(failure.getSQLState())) {
                        return false;
                    }
                    throw failure;
                }
            }
            String lookup = switch (product) {
                case "PostgreSQL" -> "SELECT 1 WHERE to_regclass('tb_onvif_device') IS NOT NULL";
                case "SQLite" -> "SELECT 1 FROM sqlite_master WHERE name = 'tb_onvif_device' COLLATE NOCASE";
                default -> throw new SQLException("Unsupported device database: " + product);
            };
            try (var result = statement.executeQuery(lookup)) {
                return result.next();
            }
        }
    }
}
