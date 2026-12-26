package io.github.lunasaw.voglander.repository.event;

import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.repository.config.SqliteForeignKeys;

/**
 * Local maintenance only. No component scan, pool, migration runner or mapper bootstrap.
 * Read projections use stable primary keys. Endpoint details are reserved for identity calculation, never receipts.
 */
public final class EventMaintenanceStore {
    private static final int PAGE = 200;
    private static final List<String> MIGRATIONS = List.of(
        "1.0.48-event-platform-prerequisites", "1.0.49-device-events", "1.0.50-device-event-menu");
    private static final Set<String> REQUIRED = Set.of(
        "tb_device", "tb_device_channel", "tb_device_registration_identity", "tb_channel_registration_identity",
        "tb_event_resource_acl", "tb_event_source_state", "tb_event", "tb_event_signal",
        "tb_user", "tb_role", "tb_user_role", "tb_role_menu", "tb_menu");

    public record Device(long id, String deviceId, int type, String ip, int port, String serverIp,
                         String extend, String updatedAt) {
        @Override
        public String toString() {
            return "Device[redacted]";
        }
    }

    public record Channel(long id, String deviceId, String channelId, String updatedAt, boolean ambiguous) {}

    public record Subject(String type, long id, List<Long> enabledRoles, boolean functional, boolean menu) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final boolean writable;
    private final boolean sqlite;

    public EventMaintenanceStore(String url, String username, String password, boolean writable) {
        var dataSource = new DriverManagerDataSource(url, username, password);
        this.jdbc = new JdbcTemplate(dataSource);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.tx.setReadOnly(!writable);
        this.writable = writable;
        this.sqlite = url.startsWith("jdbc:sqlite:");
    }

    public EventRegistrationIdentityStore registrations() {
        return new EventRegistrationIdentityStore(jdbc);
    }

    public EventResourceAclStore acl() {
        return new EventResourceAclStore(jdbc);
    }

    /** One transaction per device subtree or ACL rule. Receipts are flushed by the caller after commit. */
    public <T> T transaction(boolean write, Supplier<T> operation) {
        if (write && !writable) {
            throw new IllegalStateException("READ_ONLY");
        }
        return tx.execute(status -> {
            if (sqlite && write) {
                jdbc.execute((ConnectionCallback<Void>) con -> {
                    SqliteForeignKeys.verifyEnabled(con);
                    return null;
                });
            }
            return operation.get();
        });
    }

    public List<String> missingTables() {
        return jdbc.execute((ConnectionCallback<List<String>>) con -> {
            DatabaseMetaData metadata = con.getMetaData();
            var missing = new java.util.TreeSet<>(REQUIRED);
            String schema = "PostgreSQL".equals(metadata.getDatabaseProductName()) ? con.getSchema() : null;
            try (ResultSet tables = metadata.getTables(con.getCatalog(), schema, "tb_%", new String[] {"TABLE"})) {
                while (tables.next()) {
                    missing.remove(tables.getString("TABLE_NAME"));
                }
            }
            return List.copyOf(missing);
        });
    }

    /** A manual dialect upgrade may have tables without a ledger entry. Report both facts separately. */
    public List<String> migrationHistory() {
        Boolean ledger = jdbc.execute((ConnectionCallback<Boolean>) con -> {
            DatabaseMetaData metadata = con.getMetaData();
            String schema = "PostgreSQL".equals(metadata.getDatabaseProductName()) ? con.getSchema() : null;
            try (ResultSet tables = metadata.getTables(con.getCatalog(), schema, "schema_migration_history", new String[] {"TABLE"})) {
                while (tables.next()) {
                    if ("schema_migration_history".equals(tables.getString("TABLE_NAME"))) {
                        return true;
                    }
                }
                return false;
            }
        });
        if (!Boolean.TRUE.equals(ledger)) {
            return List.of("MIGRATION_HISTORY_UNAVAILABLE");
        }
        var recorded = jdbc.queryForList(
            "SELECT migration_key FROM schema_migration_history WHERE migration_key IN (" + placeholders(MIGRATIONS.size()) + ")",
            String.class, MIGRATIONS.toArray());
        return MIGRATIONS.stream().map(key ->
            (recorded.contains(key) ? "MIGRATION_RECORDED:" : "MIGRATION_UNRECORDED:") + key).toList();
    }

    public boolean hasEventMenu() {
        return jdbc.queryForObject("""
            SELECT COUNT(*) FROM tb_menu m
            JOIN tb_menu p ON p.id = m.parent_id AND p.status = 1
            WHERE m.menu_code = 'DeviceEventList' AND m.path = '/device/events'
              AND m.component = '/device-event/list' AND m.menu_type = 2 AND m.status = 1
              AND m.permission = 'Device:Device:Query' AND p.menu_code = 'Device' AND p.path = '/device'
            """, Long.class) == 1;
    }

    public boolean hasLegacyIdStrategy(String siteId, String deviceId) {
        String sql = """
            SELECT 1 FROM tb_event_source_state WHERE site_id = ? AND protocol = 'GB28181'
              AND dedup_strategy = 'id1'
            """;
        var args = new ArrayList<Object>();
        args.add(siteId);
        if (deviceId != null) {
            sql += " AND device_id = ?";
            args.add(deviceId);
        }
        return !jdbc.queryForList(sql + " LIMIT 1", Integer.class, args.toArray()).isEmpty();
    }

    public List<Device> devicesAfter(long cursor, String deviceId, boolean lock) {
        List<Object> args = new ArrayList<>();
        args.add(cursor);
        String sql = """
            SELECT id, device_id, type, ip, port, server_ip, extend, update_time FROM tb_device WHERE id > ?
            """;
        if (deviceId != null) {
            sql += " AND device_id = ?";
            args.add(deviceId);
        }
        args.add(PAGE);
        return jdbc.query(sql + " ORDER BY id LIMIT ?" + lock(lock), (rs, i) ->
            new Device(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getInt(5),
                rs.getString(6), rs.getString(7), rs.getString(8)), args.toArray());
    }

    /** Lock asset rows before registration rows, matching DeviceManager / DeviceChannelManager. */
    public List<Channel> channelsAfter(long cursor, String deviceId, String channelId, boolean lock) {
        List<Object> args = new ArrayList<>();
        args.add(cursor);
        String sql = """
            SELECT c.id, c.device_id, c.channel_id, c.update_time,
                   CASE WHEN EXISTS (SELECT 1 FROM tb_device_channel x
                                     WHERE x.channel_id = c.channel_id AND x.id <> c.id)
                          OR EXISTS (SELECT 1 FROM tb_device d WHERE d.device_id = c.channel_id)
                        THEN 1 ELSE 0 END
            FROM tb_device_channel c WHERE c.id > ?
            """;
        if (deviceId != null) {
            sql += " AND c.device_id = ?";
            args.add(deviceId);
        }
        if (channelId != null) {
            sql += " AND c.channel_id = ?";
            args.add(channelId);
        }
        args.add(PAGE);
        return jdbc.query(sql + " ORDER BY c.id LIMIT ?" + lock(lock), (rs, i) ->
            new Channel(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5)),
            args.toArray());
    }

    public List<Subject> subjects(String type, long id, boolean lock) {
        boolean role = "ROLE".equals(type);
        String table = role ? "tb_role" : "tb_user";
        if (jdbc.queryForList("SELECT id FROM " + table + " WHERE id = ? AND status = 1" + lock(lock),
                Long.class, id).isEmpty()) {
            return List.of();
        }
        var result = new ArrayList<Subject>();
        if (role) {
            result.add(subject("ROLE", id, List.of(id)));
        }
        List<Long> userIds = role ? jdbc.queryForList("""
            SELECT u.id FROM tb_user_role l JOIN tb_user u ON u.id = l.user_id AND u.status = 1
            WHERE l.role_id = ? ORDER BY u.id
            """, Long.class, id) : List.of(id);
        for (int start = 0; start < userIds.size(); start += PAGE) {
            List<Long> batch = userIds.subList(start, Math.min(start + PAGE, userIds.size()));
            Map<Long, List<Long>> roles = new LinkedHashMap<>();
            batch.forEach(user -> roles.put(user, new ArrayList<>()));
            jdbc.query("""
                SELECT l.user_id, l.role_id FROM tb_user_role l
                JOIN tb_role r ON r.id = l.role_id AND r.status = 1
                WHERE l.user_id IN (
                """ + placeholders(batch.size()) + ") ORDER BY l.user_id, l.role_id",
                rs -> { roles.get(rs.getLong(1)).add(rs.getLong(2)); }, batch.toArray());
            var menus = menuGrants(roles.values().stream().flatMap(List::stream).distinct().toList());
            roles.forEach((user, ids) -> result.add(subject("USER", user, ids, menus)));
        }
        return List.copyOf(result);
    }

    private record MenuGrant(long id, long parentId, String code, String permission) {}

    private Subject subject(String type, long id, List<Long> roles) {
        return subject(type, id, roles, menuGrants(roles));
    }

    private Subject subject(String type, long id, List<Long> roles, Map<Long, List<MenuGrant>> grants) {
        var menus = roles.stream().flatMap(role -> grants.getOrDefault(role, List.of()).stream()).toList();
        boolean functional = menus.stream().anyMatch(m -> "Device:Device:Query".equals(m.permission()));
        boolean menu = menus.stream().anyMatch(m -> "DeviceEventList".equals(m.code())
            && menus.stream().anyMatch(p -> "Device".equals(p.code()) && p.id() == m.parentId()));
        return new Subject(type, id, List.copyOf(roles), functional, menu);
    }

    private Map<Long, List<MenuGrant>> menuGrants(List<Long> roleIds) {
        Map<Long, List<MenuGrant>> menus = new LinkedHashMap<>();
        for (int start = 0; start < roleIds.size(); start += PAGE) {
            List<Long> batch = roleIds.subList(start, Math.min(start + PAGE, roleIds.size()));
            jdbc.query("""
                SELECT rm.role_id, m.id, m.parent_id, m.menu_code, m.permission
                FROM tb_role_menu rm JOIN tb_menu m ON m.id = rm.menu_id AND m.status = 1
                WHERE (m.permission = 'Device:Device:Query' OR m.menu_code IN ('Device', 'DeviceEventList'))
                  AND rm.role_id IN (
                """ + placeholders(batch.size()) + ")", rs -> {
                    menus.computeIfAbsent(rs.getLong(1), key -> new ArrayList<>())
                        .add(new MenuGrant(rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getString(5)));
                }, batch.toArray());
        }
        return menus;
    }

    private static String placeholders(int size) {
        return String.join(",", Collections.nCopies(size, "?"));
    }

    private String lock(boolean lock) {
        return lock ? EventRegistrationIdentityStore.writeLock(jdbc) : "";
    }
}
