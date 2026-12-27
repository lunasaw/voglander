package io.github.lunasaw.voglander.repository.event;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Tri-dialect JDBC store for generational device and channel registration identities and frozen device timezones.
 * Uses explicit conditional updates with {@code auth_version} optimistic fencing; historical rows are never deleted.
 */
@Repository
public class EventRegistrationIdentityStore {

    public record DeviceRegistrationRow(
        String registrationId,
        String siteId,
        String protocol,
        String deviceId,
        String endpointFingerprint,
        String timeZone,
        String status,
        long authVersion,
        String createdAt,
        String updatedAt,
        String retiredAt
    ) {}

    public record ChannelRegistrationRow(
        String channelRegistrationId,
        String siteId,
        String registrationId,
        String protocol,
        String deviceId,
        String channelId,
        String channelFingerprint,
        String status,
        long authVersion,
        String createdAt,
        String updatedAt,
        String retiredAt
    ) {}

    private static final String SELECT_DEVICE = """
        SELECT registration_id, site_id, protocol, device_id, endpoint_fingerprint, time_zone,
               status, auth_version, created_at, updated_at, retired_at
        FROM tb_device_registration_identity
        """;

    private static final String SELECT_CHANNEL = """
        SELECT channel_registration_id, site_id, registration_id, protocol, device_id, channel_id,
               channel_fingerprint, status, auth_version, created_at, updated_at, retired_at
        FROM tb_channel_registration_identity
        """;

    private static final RowMapper<DeviceRegistrationRow> DEVICE_MAPPER = (rs, i) -> new DeviceRegistrationRow(
        rs.getString(1),
        rs.getString(2),
        rs.getString(3),
        rs.getString(4),
        rs.getString(5),
        canonicalZone(rs.getString(6)),
        rs.getString(7),
        rs.getLong(8),
        rs.getString(9),
        rs.getString(10),
        rs.getString(11)
    );

    private static String canonicalZone(String zone) {
        // Older integrations used the JDK ZoneOffset.UTC spelling. Do not rotate their registrations.
        return "Z".equals(zone) ? "UTC" : zone;
    }

    private static final RowMapper<ChannelRegistrationRow> CHANNEL_MAPPER = (rs, i) -> channel(rs, 0);

    private static ChannelRegistrationRow channel(ResultSet rs, int offset) throws SQLException {
        return new ChannelRegistrationRow(
            rs.getString(offset + 1), rs.getString(offset + 2), rs.getString(offset + 3),
            rs.getString(offset + 4), rs.getString(offset + 5), rs.getString(offset + 6),
            rs.getString(offset + 7), rs.getString(offset + 8), rs.getLong(offset + 9),
            rs.getString(offset + 10), rs.getString(offset + 11), rs.getString(offset + 12));
    }

    private final JdbcTemplate jdbc;

    public EventRegistrationIdentityStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Read the product from the bound connection. Do not open a second connection while holding a write lock.
    static String writeLock(JdbcTemplate jdbc) {
        return jdbc.execute((ConnectionCallback<String>) connection -> switch (connection.getMetaData().getDatabaseProductName()) {
            case "SQLite" -> "";
            case "PostgreSQL", "MySQL" -> " FOR UPDATE";
            default -> throw new IllegalStateException("Unsupported event database");
        });
    }

    /** A deployment owns one site. Indexed bounds avoid a scan of all historical generations per lookup. */
    public boolean isSiteCompatible(String siteId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT (SELECT MIN(site_id) FROM tb_device_registration_identity),
                   (SELECT MAX(site_id) FROM tb_device_registration_identity),
                   (SELECT MIN(site_id) FROM tb_event_resource_acl),
                   (SELECT MAX(site_id) FROM tb_event_resource_acl),
                   (SELECT MIN(site_id) FROM tb_event_source_state),
                   (SELECT MAX(site_id) FROM tb_event_source_state)
            """, (rs, i) -> {
                // Compare outside the database so case-insensitive collations cannot alias the configured site.
                for (int column = 1; column <= 6; column++) {
                    String bound = rs.getString(column);
                    if (bound != null && !siteId.equals(bound)) {
                        return false;
                    }
                }
                return true;
            }));
    }

    public record GbVersion(String siteId, String registrationId, String channelRegistrationId, long authVersion) {}

    /** Preload only immutable version keys. Never fetch credentials or construct a transport binding here. */
    public void visitActiveGbVersions(String siteId, Consumer<GbVersion> visitor) {
        jdbc.query("""
            SELECT registration_id, NULL AS channel_registration_id, auth_version
              FROM tb_device_registration_identity WHERE site_id = ? AND protocol = 'GB28181' AND status = 'ACTIVE'
            UNION ALL
            SELECT registration_id, channel_registration_id, auth_version
              FROM tb_channel_registration_identity WHERE site_id = ? AND protocol = 'GB28181' AND status = 'ACTIVE'
            """, rs -> {
                visitor.accept(new GbVersion(siteId, rs.getString(1), rs.getString(2), rs.getLong(3)));
            }, siteId, siteId);
    }

    public record BindingRow(DeviceRegistrationRow device, ChannelRegistrationRow channel) {}

    /** A single statement prevents mixing one generation of the parent with another catalog. */
    public List<BindingRow> currentBindings(String siteId, String protocol, String deviceId) {
        return jdbc.query("""
            SELECT d.registration_id, d.site_id, d.protocol, d.device_id, d.endpoint_fingerprint, d.time_zone,
                   d.status, d.auth_version, d.created_at, d.updated_at, d.retired_at,
                   c.channel_registration_id, c.site_id, c.registration_id, c.protocol, c.device_id, c.channel_id,
                   c.channel_fingerprint, c.status, c.auth_version, c.created_at, c.updated_at, c.retired_at
            FROM tb_device_registration_identity d
            LEFT JOIN tb_channel_registration_identity c
              ON c.site_id = d.site_id AND c.registration_id = d.registration_id AND c.status = 'ACTIVE'
                 AND c.device_id = d.device_id AND c.protocol = d.protocol
            WHERE d.site_id = ? AND d.protocol = ? AND d.device_id = ? AND d.status = 'ACTIVE'
            ORDER BY c.channel_id, c.channel_registration_id
            """, (rs, i) -> new BindingRow(DEVICE_MAPPER.mapRow(rs, i),
            rs.getString(12) == null ? null : channel(rs, 11)), siteId, protocol, deviceId);
    }

    public Optional<DeviceRegistrationRow> lockDevice(String siteId, String registrationId) {
        return jdbc.query(SELECT_DEVICE + " WHERE site_id = ? AND registration_id = ?" + writeLock(jdbc),
            DEVICE_MAPPER, siteId, registrationId).stream().findFirst();
    }

    public Optional<ChannelRegistrationRow> lockChannel(String siteId, String registrationId, String childId) {
        return jdbc.query(SELECT_CHANNEL
            + " WHERE site_id = ? AND registration_id = ? AND channel_registration_id = ?" + writeLock(jdbc),
            CHANNEL_MAPPER, siteId, registrationId, childId).stream().findFirst();
    }

    public Optional<DeviceRegistrationRow> lockActiveDevice(String siteId, String protocol, String deviceId) {
        return jdbc.query(SELECT_DEVICE
            + " WHERE site_id = ? AND protocol = ? AND device_id = ? AND status = 'ACTIVE'" + writeLock(jdbc),
            DEVICE_MAPPER, siteId, protocol, deviceId).stream().findFirst();
    }

    public List<DeviceRegistrationRow> lockActiveDevicesByDeviceId(String siteId, String deviceId) {
        return jdbc.query(SELECT_DEVICE
            + " WHERE site_id = ? AND device_id = ? AND status = 'ACTIVE' ORDER BY protocol, registration_id" + writeLock(jdbc),
            DEVICE_MAPPER, siteId, deviceId);
    }

    /**
     * Revocation only. A missing deployment site cannot be used to look up a new owner.
     * Legacy deployments may have no registration tables at all. Check metadata before
     * issuing SQL so a missing table does not abort a PostgreSQL management transaction.
     */
    public List<DeviceRegistrationRow> lockActiveDevicesForInvalidation(String deviceId) {
        return lockActiveDevicesForInvalidation(deviceId, null);
    }

    public List<DeviceRegistrationRow> lockActiveDevicesForInvalidation(String deviceId, String protocol) {
        record Tables(boolean parent, boolean child) {}
        var installed = jdbc.execute((ConnectionCallback<Tables>) connection -> {
            var metadata = connection.getMetaData();
            String schema = "PostgreSQL".equals(metadata.getDatabaseProductName()) ? connection.getSchema() : null;
            boolean parent = false;
            boolean child = false;
            try (var tables = metadata.getTables(connection.getCatalog(), schema, "tb_%_registration_identity",
                    new String[] {"TABLE"})) {
                while (tables.next()) {
                    if (schema != null && !schema.equals(tables.getString("TABLE_SCHEM"))) {
                        continue;
                    }
                    String table = tables.getString("TABLE_NAME");
                    parent |= "tb_device_registration_identity".equalsIgnoreCase(table);
                    child |= "tb_channel_registration_identity".equalsIgnoreCase(table);
                }
            }
            return new Tables(parent, child);
        });
        if (!installed.parent() || !installed.child()) {
            if (installed.parent() || installed.child()) {
                // A partial installation can still carry an approved generation. If it belongs
                // to this asset, roll back the edit rather than let it revive after repair.
                String table = installed.parent() ? "tb_device_registration_identity" : "tb_channel_registration_identity";
                var matches = jdbc.query("SELECT device_id, protocol FROM " + table
                    + " WHERE device_id = ? AND status = 'ACTIVE'" + writeLock(jdbc),
                    (rs, i) -> deviceId.equals(rs.getString(1)) && (protocol == null || protocol.equals(rs.getString(2))), deviceId);
                if (matches.contains(true)) {
                    throw new IllegalStateException("Incomplete event registration schema");
                }
            }
            return List.of();
        }
        return jdbc.query(SELECT_DEVICE
            + " WHERE device_id = ? AND status = 'ACTIVE' ORDER BY site_id, protocol, registration_id" + writeLock(jdbc),
            DEVICE_MAPPER, deviceId).stream().filter(row -> deviceId.equals(row.deviceId())).toList();
    }

    public boolean hasPreviousOwner(String siteId, String registrationId, String deviceId, String channelId) {
        return !jdbc.queryForList("""
            SELECT 1 FROM tb_channel_registration_identity
            WHERE site_id = ? AND device_id = ? AND channel_id = ? AND registration_id <> ?
            LIMIT 1
            """ + writeLock(jdbc), Integer.class, siteId, deviceId, channelId, registrationId).isEmpty();
    }

    public Optional<ChannelRegistrationRow> lockActiveChannel(String siteId, String registrationId, String channelId) {
        return jdbc.query(SELECT_CHANNEL
            + " WHERE site_id = ? AND registration_id = ? AND channel_id = ? AND status = 'ACTIVE'" + writeLock(jdbc),
            CHANNEL_MAPPER, siteId, registrationId, channelId).stream().findFirst();
    }

    public Optional<DeviceRegistrationRow> findActiveDevice(String siteId, String protocol, String deviceId) {
        return jdbc.query(
            SELECT_DEVICE + " WHERE site_id = ? AND protocol = ? AND device_id = ? AND status = 'ACTIVE'",
            DEVICE_MAPPER, siteId, protocol, deviceId
        ).stream().findFirst();
    }

    public List<DeviceRegistrationRow> findActiveDevicesByDeviceId(String siteId, String deviceId) {
        return jdbc.query(
            SELECT_DEVICE + " WHERE site_id = ? AND device_id = ? AND status = 'ACTIVE' ORDER BY protocol, registration_id",
            DEVICE_MAPPER, siteId, deviceId
        );
    }

    public List<DeviceRegistrationRow> findActiveDevicesByProtocol(String siteId, String protocol) {
        return jdbc.query(
            SELECT_DEVICE + " WHERE site_id = ? AND protocol = ? AND status = 'ACTIVE' ORDER BY device_id, registration_id",
            DEVICE_MAPPER, siteId, protocol
        );
    }

    public Optional<DeviceRegistrationRow> findDeviceByRegistrationId(String siteId, String registrationId) {
        return jdbc.query(
            SELECT_DEVICE + " WHERE site_id = ? AND registration_id = ?",
            DEVICE_MAPPER, siteId, registrationId
        ).stream().findFirst();
    }

    public List<DeviceRegistrationRow> findAllDevices(String siteId, String protocol, String deviceId) {
        return jdbc.query(
            SELECT_DEVICE + " WHERE site_id = ? AND protocol = ? AND device_id = ? ORDER BY created_at, registration_id",
            DEVICE_MAPPER, siteId, protocol, deviceId
        );
    }

    public List<DeviceRegistrationRow> devices(String siteId, String deviceId, boolean lock) {
        String order = " ORDER BY device_id, protocol, registration_id" + (lock ? writeLock(jdbc) : "");
        return deviceId == null
            ? jdbc.query(SELECT_DEVICE + " WHERE site_id = ?" + order, DEVICE_MAPPER, siteId)
            : jdbc.query(SELECT_DEVICE + " WHERE site_id = ? AND device_id = ?" + order, DEVICE_MAPPER, siteId, deviceId);
    }

    public List<ChannelRegistrationRow> channels(String siteId, String deviceId, boolean lock) {
        String order = " ORDER BY device_id, channel_id, channel_registration_id" + (lock ? writeLock(jdbc) : "");
        return deviceId == null
            ? jdbc.query(SELECT_CHANNEL + " WHERE site_id = ?" + order, CHANNEL_MAPPER, siteId)
            : jdbc.query(SELECT_CHANNEL + " WHERE site_id = ? AND device_id = ?" + order, CHANNEL_MAPPER, siteId, deviceId);
    }

    public int insertDevice(DeviceRegistrationRow row) {
        return jdbc.update("""
            INSERT INTO tb_device_registration_identity (
                registration_id, site_id, protocol, device_id, endpoint_fingerprint, time_zone,
                status, auth_version, created_at, updated_at, retired_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            row.registrationId(), row.siteId(), row.protocol(), row.deviceId(),
            row.endpointFingerprint(), row.timeZone(), row.status(), row.authVersion(),
            row.createdAt(), row.updatedAt(), row.retiredAt());
    }

    public int updateDeviceStatus(String siteId, String registrationId, String expectedStatus, long expectedAuthVersion,
                                  String newStatus, String updatedAt, String retiredAt) {
        return jdbc.update("""
            UPDATE tb_device_registration_identity
            SET status = ?, auth_version = auth_version + 1, updated_at = ?, retired_at = ?
            WHERE site_id = ? AND registration_id = ? AND status = ? AND auth_version = ?
            """,
            newStatus, updatedAt, retiredAt, siteId, registrationId, expectedStatus, expectedAuthVersion);
    }

    public int freezeDeviceTimeZoneInPlace(String siteId, String registrationId, long expectedAuthVersion,
                                           String timeZone, String updatedAt) {
        return jdbc.update("""
            UPDATE tb_device_registration_identity
            SET time_zone = ?, auth_version = auth_version + 1, updated_at = ?
            WHERE site_id = ? AND registration_id = ? AND status = 'ACTIVE' AND time_zone IS NULL AND auth_version = ?
            """,
            timeZone, updatedAt, siteId, registrationId, expectedAuthVersion);
    }

    public Optional<ChannelRegistrationRow> findActiveChannel(String siteId, String registrationId, String channelId) {
        return jdbc.query(
            SELECT_CHANNEL + " WHERE site_id = ? AND registration_id = ? AND channel_id = ? AND status = 'ACTIVE'",
            CHANNEL_MAPPER, siteId, registrationId, channelId
        ).stream().findFirst();
    }

    public Optional<ChannelRegistrationRow> findChannelByRegistrationId(String siteId, String channelRegistrationId) {
        return jdbc.query(
            SELECT_CHANNEL + " WHERE site_id = ? AND channel_registration_id = ?",
            CHANNEL_MAPPER, siteId, channelRegistrationId
        ).stream().findFirst();
    }

    public List<ChannelRegistrationRow> findAllChannels(String siteId, String registrationId, String channelId) {
        return jdbc.query(
            SELECT_CHANNEL + " WHERE site_id = ? AND registration_id = ? AND channel_id = ? ORDER BY created_at, channel_registration_id",
            CHANNEL_MAPPER, siteId, registrationId, channelId
        );
    }

    public int insertChannel(ChannelRegistrationRow row) {
        return jdbc.update("""
            INSERT INTO tb_channel_registration_identity (
                channel_registration_id, site_id, registration_id, protocol, device_id, channel_id,
                channel_fingerprint, status, auth_version, created_at, updated_at, retired_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            row.channelRegistrationId(), row.siteId(), row.registrationId(), row.protocol(),
            row.deviceId(), row.channelId(), row.channelFingerprint(), row.status(),
            row.authVersion(), row.createdAt(), row.updatedAt(), row.retiredAt());
    }

    public int updateChannelStatus(String siteId, String channelRegistrationId, String expectedStatus,
                                   long expectedAuthVersion, String newStatus, String updatedAt, String retiredAt) {
        return jdbc.update("""
            UPDATE tb_channel_registration_identity
            SET status = ?, auth_version = auth_version + 1, updated_at = ?, retired_at = ?
            WHERE site_id = ? AND channel_registration_id = ? AND status = ? AND auth_version = ?
            """,
            newStatus, updatedAt, retiredAt, siteId, channelRegistrationId, expectedStatus, expectedAuthVersion);
    }

    public int transitionActiveChannelsForDevice(String siteId, String registrationId, String newStatus,
                                                 String updatedAt, String retiredAt) {
        return jdbc.update("""
            UPDATE tb_channel_registration_identity
            SET status = ?, auth_version = auth_version + 1, updated_at = ?, retired_at = ?
            WHERE site_id = ? AND registration_id = ? AND status = 'ACTIVE'
            """,
            newStatus, updatedAt, retiredAt, siteId, registrationId);
    }
}
