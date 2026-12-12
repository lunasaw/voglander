package io.github.lunasaw.voglander.web.api.onvif;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import com.alibaba.fastjson2.JSON;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples.History;
import org.springframework.web.server.ResponseStatusException;

@Component
class OnvifRegistry {
    record Camera(String id, String name, String node, String address, Boolean startupExample,
                  String status, List<History> startupHistory) {
        Camera(String id, String name, String node, String address) {
            this(id, name, node, address, null, null, null);
        }

        boolean offlineExample() { return Boolean.TRUE.equals(startupExample); }
    }
    private final JdbcTemplate jdbc;
    OnvifRegistry(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    Camera find(String node, String endpoint) {
        return jdbc.query("SELECT id, label, server_id, endpoint FROM tb_onvif_device WHERE server_id = ? AND endpoint = ?",
            (rs, n) -> new Camera(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), node, endpoint)
            .stream().findFirst().orElse(null);
    }

    List<Camera> list() {
        return jdbc.query("SELECT id, label, server_id, endpoint FROM tb_onvif_device ORDER BY label, id",
            (rs, n) -> new Camera(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))
            .stream().map(this::withStartupHistory).toList();
    }

    Camera get(String id) {
        return jdbc.query("SELECT id, label, server_id, endpoint FROM tb_onvif_device WHERE id = ?",
            (rs, n) -> new Camera(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), id)
            .stream().findFirst().map(this::withStartupHistory)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ONVIF 设备不存在"));
    }

    private Camera withStartupHistory(Camera camera) {
        if (!StartupOfflineDeviceExamples.reservedOnvifEndpoint(camera.id(), camera.address())) return camera;
        String id = "onvif-" + camera.id();
        var metadata = jdbc.query("SELECT extend FROM tb_device WHERE device_id = ? AND type = ?",
            (rs, n) -> rs.getString(1), id, DeviceAgreementEnum.ONVIF_IPC.getType());
        var history = StartupOfflineDeviceExamples.readHistory(id, metadata.isEmpty() ? null : metadata.get(0));
        return new Camera(camera.id(), camera.name(), camera.node(), camera.address(), true, "offline", history);
    }

    @Transactional
    public Camera save(String id, String name, String node, String endpoint) {
        if (name == null || name.isBlank() || name.length() > 80) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备名称需在 1 到 80 字符之间");
        String label = name.strip();
        URI address = URI.create(endpoint);
        int port = address.getPort() >= 0 ? address.getPort() : ("https".equals(address.getScheme()) ? 443 : 80);
        final int type = DeviceAgreementEnum.ONVIF_IPC.getType();
        String extend = JSON.toJSONString(Map.of("onvif", Map.of("schemaVersion", 1, "serviceAddress", endpoint, "mediaNodeId", node)));
        Camera existing = find(node, endpoint);
        if (existing != null && !existing.id().equals(id)) throw duplicate();
        try {
            if (id == null) {
                id = UUID.randomUUID().toString();
                jdbc.update("INSERT INTO tb_device (device_id, type, status, name, ip, port, server_ip, extend) VALUES (?, ?, 0, ?, ?, ?, ?, ?)",
                    "onvif-" + id, type, label, address.getHost(), port, node, extend);
                jdbc.update("INSERT INTO tb_onvif_device (id, label, server_id, endpoint) VALUES (?, ?, ?, ?)", id, label, node, endpoint);
            } else if (jdbc.update("UPDATE tb_onvif_device SET label = ?, server_id = ?, endpoint = ? WHERE id = ?",
                label, node, endpoint, id) != 1) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ONVIF 设备不存在");
            } else if (jdbc.update("UPDATE tb_device SET name = ?, ip = ?, port = ?, server_ip = ?, extend = ?, update_time = CURRENT_TIMESTAMP"
                + " WHERE device_id = ? AND type = ?", label, address.getHost(), port, node, extend, "onvif-" + id, type) != 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "设备资产关联不存在，请检查数据");
            }
        } catch (DataIntegrityViolationException ex) {
            throw duplicate();
        } catch (UncategorizedSQLException ex) {
            int code = ex.getSQLException().getErrorCode();
            if ((code & 0xff) == 19) throw duplicate(); // SQLite constraint errors do not always have a SQLState.
            throw ex;
        }
        return new Camera(id, label, node, endpoint);
    }

    @Transactional
    public void delete(String id) {
        if (jdbc.update("DELETE FROM tb_onvif_device WHERE id = ?", id) != 1) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ONVIF 设备不存在");
        }
        if (hasTrustTable()) {
            jdbc.update("DELETE FROM tb_onvif_credential_trust WHERE camera_id = ?", id);
        }
        jdbc.update("DELETE FROM tb_device WHERE device_id = ? AND type = ?", "onvif-" + id, DeviceAgreementEnum.ONVIF_IPC.getType());
    }

    /** Databases created before the credential migration can still contain cameras. */
    private boolean hasTrustTable() {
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

    private static ResponseStatusException duplicate() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "该媒体节点已添加此设备");
    }
}
