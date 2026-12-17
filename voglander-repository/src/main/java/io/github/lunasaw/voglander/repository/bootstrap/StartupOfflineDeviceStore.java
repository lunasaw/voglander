package io.github.lunasaw.voglander.repository.bootstrap;

import java.sql.Timestamp;
import java.time.Instant;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Conditional inserts keep the original inventory, channel and position rows on upgrades. */
@Repository
public class StartupOfflineDeviceStore {
    private final JdbcTemplate jdbc;

    public StartupOfflineDeviceStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean recorded(String marker) {
        return exists("SELECT COUNT(*) FROM tb_business_setting_kv WHERE setting_key = ?", marker);
    }

    public int record(String marker, long epochMillis) {
        return jdbc.update("""
            INSERT INTO tb_business_setting_kv (setting_key, boolean_value, revision, updated_epoch_ms)
            VALUES (?, 1, 1, ?)
            """, marker, epochMillis);
    }

    public boolean hasGb(int ipc, int nvr) {
        return exists("SELECT COUNT(*) FROM tb_device WHERE type IN (?, ?)", ipc, nvr);
    }

    public boolean hasOnvif(int type) {
        return exists("SELECT COUNT(*) FROM tb_onvif_device")
            || exists("SELECT COUNT(*) FROM tb_device WHERE type = ?", type);
    }

    public boolean registered(String id, String address) {
        return exists("SELECT COUNT(*) FROM tb_onvif_device WHERE id = ? AND endpoint = ?", id, address);
    }

    public boolean hasPlatform() {
        return exists("SELECT COUNT(*) FROM tb_cascade_platform");
    }

    public String offlineMetadata(String deviceId, int type) {
        var rows = jdbc.query("SELECT extend FROM tb_device WHERE device_id = ? AND type = ? AND status = 0",
            (rs, n) -> rs.getString(1), deviceId, type);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public int insertDevice(String deviceId, int type, String name, String ip, String server,
                            Instant registered, Instant seenAt, String metadata) {
        return jdbc.update("""
            INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip, register_time, keepalive_time, extend)
            SELECT ?, ?, 0, ?, ?, 0, ?, ?, ?, ?
            WHERE NOT EXISTS (SELECT 1 FROM tb_device WHERE device_id = ?)
            """, deviceId, type, name, ip, server, Timestamp.from(registered), Timestamp.from(seenAt), metadata, deviceId);
    }

    public int insertChannel(String deviceId, String channelId, String name, Instant seenAt) {
        return jdbc.update("""
            INSERT INTO tb_device_channel
                (device_id, channel_id, name, status, last_seen_time, status_source)
            SELECT ?, ?, ?, 0, ?, 'MANUAL'
            WHERE NOT EXISTS (SELECT 1 FROM tb_device_channel WHERE device_id = ? AND channel_id = ?)
            """, deviceId, channelId, name, Timestamp.from(seenAt), deviceId, channelId);
    }

    public int insertRegistration(String registryId, String name, String server, String address) {
        return jdbc.update("""
            INSERT INTO tb_onvif_device (id, label, server_id, endpoint) VALUES (?, ?, ?, ?)
            """, registryId, name, server, address);
    }

    public int insertPlatform(String platformId, String ip, String metadata) {
        return jdbc.update("""
            INSERT INTO tb_cascade_platform
                (platform_id, platform_ip, platform_port, platform_domain, local_client_id, local_ip,
                 local_port, enabled, register_status, extend)
            VALUES (?, ?, 0, '00000000', '00000000001320009901', ?, 0, 0, 0, ?)
            """, platformId, ip, ip, metadata);
    }

    public int insertPosition(String deviceId, String channelId, String longitude, String latitude,
                              Instant seenAt, String metadata) {
        var seen = Timestamp.from(seenAt);
        return jdbc.update("""
            INSERT INTO tb_device_position
                (device_id, channel_id, longitude, latitude, position_time, create_time, extend)
            SELECT ?, ?, ?, ?, ?, ?, ?
            WHERE NOT EXISTS (SELECT 1 FROM tb_device_position WHERE device_id = ?)
            """, deviceId, channelId, longitude, latitude, seen, seen, metadata, deviceId);
    }

    private boolean exists(String sql, Object... args) {
        Long count = jdbc.queryForObject(sql, Long.class, args);
        return count != null && count > 0;
    }
}
