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
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public StartupOfflineDeviceInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        // A marker in the existing DB KV table survives deletes and upgrades. It is not exposed by the public
        // typed preference whitelist. It commits atomically with all seeded inventory rows.
        if (recorded()) return;
        try {
            transaction.executeWithoutResult(ignored -> {
                if (recorded()) return;
                jdbc.update("""
                    INSERT INTO tb_business_setting_kv (setting_key, boolean_value, revision, updated_epoch_ms)
                    VALUES (?, 1, 1, ?)
                    """, MARKER, System.currentTimeMillis());
                if (count("SELECT COUNT(*) FROM tb_device WHERE type IN (?, ?)", GB_TYPE, DeviceAgreementEnum.GB28181_NVR.getType()) == 0) {
                    for (var row : GB) addGb(row);
                }
                if (count("SELECT COUNT(*) FROM tb_onvif_device") == 0
                    && count("SELECT COUNT(*) FROM tb_device WHERE type = ?", ONVIF_TYPE) == 0) {
                    for (var row : ONVIF) addOnvif(row);
                }
                if (count("SELECT COUNT(*) FROM tb_cascade_platform") == 0) addUpstreamPlatform();
            });
        } catch (DataAccessException concurrentOrFailed) {
            // The other transaction may have installed the marker before this writer obtained the DB lock.
            if (!recorded()) throw concurrentOrFailed;
        }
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

    private boolean recorded() { return count("SELECT COUNT(*) FROM tb_business_setting_kv WHERE setting_key = ?", MARKER) != 0; }

    private long count(String sql, Object... args) {
        Long result = jdbc.queryForObject(sql, Long.class, args);
        return result == null ? 0 : result;
    }
}
