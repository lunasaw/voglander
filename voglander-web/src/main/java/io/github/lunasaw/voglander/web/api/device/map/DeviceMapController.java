package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Device positions are independent of whether the synthetic evidence plugin is installed. */
@RestController
@RequestMapping("/api/v1/device-map")
@ConditionalOnProperty(name = "voglander.device-map.enabled", havingValue = "true")
public class DeviceMapController {
    private final AuthService auth;
    private final JdbcTemplate data;
    private final String webKey;
    private final String datum;
    private final Map<String, String> bindings;

    public DeviceMapController(AuthService auth, JdbcTemplate data,
            @Value("${voglander.device-map.amap-web-key:}") String webKey,
            @Value("${voglander.device-map.coordinate-system:UNKNOWN}") String datum,
            @Value("${voglander.device-map.evidence-bindings:}") String configuredBindings) {
        this.auth = auth;
        this.data = data;
        this.webKey = webKey.trim();
        this.datum = datum.trim().toUpperCase(Locale.ROOT);
        if (!List.of("UNKNOWN", "WGS84", "GCJ02").contains(this.datum)) {
            throw new IllegalArgumentException("Invalid device map coordinate-system");
        }
        if (!this.webKey.isEmpty() && !this.webKey.matches("[A-Za-z0-9_]{8,128}")) {
            throw new IllegalArgumentException("Invalid AMap JS API key");
        }
        var parsed = new LinkedHashMap<String,String>();
        for (String entry : configuredBindings.split(",")) {
            if (entry.isBlank()) continue;
            String[] pair = entry.trim().split("=", -1);
            if (pair.length != 2 || !pair[0].matches("[a-z0-9_-]{1,40}") || !pair[1].matches("[0-9]{20}")
                || parsed.putIfAbsent(pair[0], pair[1]) != null) {
                throw new IllegalArgumentException("Invalid device map evidence binding");
            }
        }
        bindings = Map.copyOf(parsed);
    }

    private void authorize(String value) {
        if (!VisionController.canManage(auth, value)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    @GetMapping
    public AjaxResult<Overview> overview(@RequestHeader(value = "Authorization", required = false) String token) {
        authorize(token);
        var rows = data.query("""
            SELECT d.device_id, d.name, d.status, p.longitude, p.latitude, p.position_time, p.create_time
            FROM tb_device d
            LEFT JOIN tb_device_position p ON p.id = (
                SELECT p2.id FROM tb_device_position p2 WHERE p2.device_id = d.device_id
                ORDER BY p2.position_time DESC, p2.id DESC LIMIT 1)
            WHERE LENGTH(d.device_id) = 20
            ORDER BY d.device_id LIMIT 500
            """, (rs, n) -> fromRow(rs));
        return AjaxResult.success(new Overview(webKey, datum, bindings, rows));
    }

    @GetMapping("/position-at")
    public AjaxResult<Pin> at(@RequestHeader(value = "Authorization", required = false) String token,
                             @RequestParam("source") String source, @RequestParam("millis") long millis) {
        authorize(token);
        String device = bindings.get(source);
        if (device == null || millis < 0 || millis > System.currentTimeMillis()+60_000L) {
            return AjaxResult.success((Pin) null);
        }
        var receivedBy = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
        var rows = data.query("""
            SELECT d.device_id, d.name, d.status, p.longitude, p.latitude, p.position_time, p.create_time
            FROM tb_device_position p JOIN tb_device d ON d.device_id = p.device_id
            WHERE p.device_id = ? AND p.create_time <= ?
            ORDER BY p.position_time DESC, p.id DESC LIMIT 1
            """, setter -> {
            setter.setString(1, device);
            setter.setObject(2, receivedBy);
        }, (rs, n) -> fromRow(rs));
        return AjaxResult.success(rows.isEmpty() ? null : rows.get(0));
    }

    private Pin fromRow(ResultSet rs) throws SQLException {
        String lon = rs.getString("longitude");
        String lat = rs.getString("latitude");
        var values = coordinates(lon, lat);
        return new Pin(rs.getString("device_id"), rs.getString("name"), rs.getInt("status"),
            values, rs.getString("position_time"), rs.getString("create_time"), datum);
    }

    static double[] coordinates(String lon, String lat) {
        if (lon == null || lat == null) return null;
        try {
            double x = Double.parseDouble(lon);
            double y = Double.parseDouble(lat);
            if (!Double.isFinite(x) || !Double.isFinite(y) || Math.abs(x)>180 || Math.abs(y)>90
                || (x == 0 && y == 0)) return null;
            return new double[]{x,y};
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    public record Pin(String deviceId, String name, int status, double[] raw, String reportedAt,
                      String receivedAt, String coordinateSystem) {}
    public record Overview(String webKey, String coordinateSystem, Map<String,String> bindings, List<Pin> devices) {}
}
