package io.github.lunasaw.voglander.web.config;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples.*;

/** One-time startup inventory seed, after dialect-specific schema initialization. No transport calls. */
@Component
@ConditionalOnProperty(name = "voglander.bootstrap.offline-device-examples", havingValue = "true")
public class StartupOfflineDeviceInitializer {
    static final String MARKER = "bootstrap.startupDeviceExamples.v1";
    static final String LOCATION_MARKER = "bootstrap.startupDeviceExampleLocations.v1";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public StartupOfflineDeviceInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        seedOnce(MARKER, () -> {
            if (count("SELECT COUNT(*) FROM tb_device WHERE type IN (?, ?)",
                GB_TYPE, DeviceAgreementEnum.GB28181_NVR.getType()) == 0) {
                for (var row : GB) addGb(row);
            }
            if (count("SELECT COUNT(*) FROM tb_onvif_device") == 0
                && count("SELECT COUNT(*) FROM tb_device WHERE type = ?", ONVIF_TYPE) == 0) {
                for (var row : ONVIF) addOnvif(row);
            }
            if (count("SELECT COUNT(*) FROM tb_cascade_platform") == 0) addUpstreamPlatform();
        });
        seedOnce(LOCATION_MARKER, () -> {
            for (var row : GB) addPosition(row, GB_TYPE);
            for (var row : ONVIF) {
                if (count("SELECT COUNT(*) FROM tb_onvif_device WHERE id = ? AND endpoint = ?",
                    row.registryId(), row.address()) != 0) {
                    addPosition(row, ONVIF_TYPE);
                }
            }
        });
    }

    private void seedOnce(String marker, Runnable insert) {
        // These markers survive deletes and upgrades and commit atomically with their respective data.
        if (recorded(marker)) return;
        try {
            transaction.executeWithoutResult(ignored -> {
                if (recorded(marker)) return;
                jdbc.update("""
                    INSERT INTO tb_business_setting_kv (setting_key, boolean_value, revision, updated_epoch_ms)
                    VALUES (?, 1, 1, ?)
                    """, marker, System.currentTimeMillis());
                insert.run();
            });
        } catch (DataAccessException concurrentOrFailed) {
            if (!recorded(marker)) throw concurrentOrFailed;
        }
    }

    private void addPosition(Example row, int type) {
        var metadata = jdbc.query("SELECT extend FROM tb_device WHERE device_id = ? AND type = ? AND status = 0",
            (rs, n) -> rs.getString(1), row.deviceId(), type);
        if (metadata.isEmpty() || readHistory(row.deviceId(), metadata.get(0)).isEmpty()) return;
        var seen = Timestamp.from(row.seenAt());
        // Do not add anything for a deleted device or override any position, even if its datum is unknown.
        jdbc.update("""
            INSERT INTO tb_device_position
                (device_id, channel_id, longitude, latitude, position_time, create_time, extend)
            SELECT ?, ?, ?, ?, ?, ?, ?
            WHERE NOT EXISTS (SELECT 1 FROM tb_device_position WHERE device_id = ?)
            """, row.deviceId(), row.channelId(), row.longitude(), row.latitude(), seen, seen,
            row.positionMetadata(), row.deviceId());
    }

    private void addGb(Example row) {
        if (!insertDevice(row, GB_TYPE)) return;
        jdbc.update("""
            INSERT INTO tb_device_channel
                (device_id, channel_id, name, status, last_seen_time, status_source)
            SELECT ?, ?, ?, 0, ?, 'MANUAL'
            WHERE NOT EXISTS (SELECT 1 FROM tb_device_channel WHERE device_id = ? AND channel_id = ?)
            """, row.deviceId(), row.channelId(), "启动示例 · 主通道", Timestamp.from(row.seenAt()),
            row.deviceId(), row.channelId());
    }

    private void addOnvif(Example row) {
        if (!insertDevice(row, ONVIF_TYPE)) return;
        jdbc.update("""
            INSERT INTO tb_onvif_device (id, label, server_id, endpoint) VALUES (?, ?, ?, ?)
            """, row.registryId(), row.name(), NO_SERVER, row.address());
    }

    private void addUpstreamPlatform() {
        // Disabled, offline, no credentials and no real remote transport address.
        jdbc.update("""
            INSERT INTO tb_cascade_platform
                (platform_id, platform_ip, platform_port, platform_domain, local_client_id, local_ip,
                 local_port, enabled, register_status, extend)
            VALUES (?, ?, 0, '00000000', '00000000001320009901', ?, 0, 0, 0, ?)
            """, StartupExampleIdentity.UPSTREAM_PLATFORM_ID, NO_NETWORK_IP, NO_NETWORK_IP,
            JSON.toJSONString(Map.of("startupExample", true, "name", "启动示例 · 上级平台")));
    }

    private boolean insertDevice(Example row, int type) {
        var registered = Timestamp.from(Instant.parse(row.history().get(0).at()));
        return jdbc.update("""
            INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip, register_time, keepalive_time, extend)
            SELECT ?, ?, 0, ?, ?, 0, ?, ?, ?, ?
            WHERE NOT EXISTS (SELECT 1 FROM tb_device WHERE device_id = ?)
            """, row.deviceId(), type, row.name(), NO_NETWORK_IP, NO_SERVER, registered, Timestamp.from(row.seenAt()),
            row.metadata(), row.deviceId()) == 1;
    }

    private boolean recorded(String marker) {
        return count("SELECT COUNT(*) FROM tb_business_setting_kv WHERE setting_key = ?", marker) != 0;
    }

    private long count(String sql, Object... args) {
        Long result = jdbc.queryForObject(sql, Long.class, args);
        return result == null ? 0 : result;
    }
}
