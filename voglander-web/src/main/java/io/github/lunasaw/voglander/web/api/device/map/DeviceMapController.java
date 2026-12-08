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
    /** Illustrative map pins only: never persisted, enrolled, or eligible for evidence lookup. */
    private static final Instant SAMPLE_HISTORY_START = Instant.parse("2026-01-15T01:00:00Z");
    private static final List<SamplePin> SAMPLE_DEVICES = List.of(
        sample("gb-01", "模拟国标 · 机位 01", "GB28181", 121.4893, 31.2377, 0),
        sample("gb-02", "模拟国标 · 机位 02", "GB28181", 121.5023, 31.2427, 1),
        sample("gb-03", "模拟国标 · 机位 03", "GB28181", 121.4784, 31.2304, 2),
        sample("onvif-01", "模拟 ONVIF · 机位 01", "ONVIF", 121.4832, 31.2490, 3),
        sample("onvif-02", "模拟 ONVIF · 机位 02", "ONVIF", 121.4989, 31.2293, 4),
        sample("onvif-03", "模拟 ONVIF · 机位 03", "ONVIF", 121.5075, 31.2339, 5));

    private final AuthService auth;
    private final JdbcTemplate data;
    private final AmapBusinessSettings settings;
    private final String datum;
    private final Map<String, String> bindings;

    public DeviceMapController(AuthService auth, JdbcTemplate data,
            AmapBusinessSettings settings,
            @Value("${voglander.device-map.coordinate-system:UNKNOWN}") String datum,
            @Value("${voglander.device-map.evidence-bindings:}") String configuredBindings) {
        this.auth = auth;
        this.data = data;
        this.settings = settings;
        this.datum = datum.trim().toUpperCase(Locale.ROOT);
        if (!List.of("UNKNOWN", "WGS84", "GCJ02").contains(this.datum)) {
            throw new IllegalArgumentException("Invalid device map coordinate-system");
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
        var config = settings.current();
        return AjaxResult.success(new Overview(config.ready() ? config.webKey() : "", datum, bindings, rows, SAMPLE_DEVICES));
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
    private static SamplePin sample(String suffix, String name, String protocol, double lon, double lat,
                                    long hourOffset) {
        // These display-only coordinates are authored in GCJ02, independent of the runtime device datum.
        var start = SAMPLE_HISTORY_START.plusSeconds(hourOffset * 3_600);
        var history = "GB28181".equals(protocol) ? List.of(
            event(SampleEventKind.REGISTER, start, 0, "模拟国标设备注册成功"),
            event(SampleEventKind.CATALOG, start, 34, "模拟平台收到设备目录，包含 1 个视频通道"),
            event(SampleEventKind.HEARTBEAT, start, 98, "模拟平台收到设备心跳"),
            event(SampleEventKind.OFFLINE, start, 310, "模拟设备心跳超时，状态变为离线"))
            : List.of(
                event(SampleEventKind.DISCOVERY, start, 0, "模拟通过 ONVIF 发现设备"),
                event(SampleEventKind.CATALOG, start, 42, "模拟读取 ONVIF 媒体配置，包含 1 个视频通道"),
                event(SampleEventKind.OFFLINE, start, 270, "模拟设备探测超时，状态变为离线"));
        return new SamplePin("sample-map-" + suffix, name, 0, List.of(lon, lat), null, null, "GCJ02", protocol, history);
    }

    private static SampleEvent event(SampleEventKind kind, Instant start, long offset, String summary) {
        return new SampleEvent(kind, start.plusSeconds(offset).toString(), summary);
    }

    public enum SampleEventKind { REGISTER, CATALOG, DISCOVERY, HEARTBEAT, OFFLINE }
    public record SampleEvent(SampleEventKind kind, String at, String summary) {}
    public record SamplePin(String deviceId, String name, int status, List<Double> raw, String reportedAt,
                            String receivedAt, String coordinateSystem, String protocol, List<SampleEvent> history) {}
    public record Overview(String webKey, String coordinateSystem, Map<String,String> bindings, List<Pin> devices,
                           List<SamplePin> sampleDevices) {}
}
