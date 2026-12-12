package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.RegionLabel;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples.History;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
    private final AmapBusinessSettings settings;
    private final String datum;
    private final ImageCollectionRegionService regionBindings;
    private final TianyanRegionCatalog regions;
    private final Map<String, String> bindings;

    public DeviceMapController(AuthService auth, JdbcTemplate data,
            AmapBusinessSettings settings, ImageCollectionRegionService regionBindings, TianyanRegionCatalog regions,
            @Value("${voglander.device-map.coordinate-system:UNKNOWN}") String datum,
            @Value("${voglander.device-map.evidence-bindings:}") String configuredBindings) {
        this.auth = auth;
        this.data = data;
        this.settings = settings;
        this.regionBindings = regionBindings;
        this.regions = regions;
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

    // Settings failures also extend ResponseStatusException. Only map this controller's authorization denial.
    private static final class MapAccessDenied extends ResponseStatusException {
        MapAccessDenied() {
            super(HttpStatus.FORBIDDEN);
        }
    }

    private void authorize(String value) {
        if (!VisionController.canManage(auth, value)) throw new MapAccessDenied();
    }

    @ExceptionHandler(MapAccessDenied.class)
    public ResponseEntity<AjaxResult<Void>> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(HttpStatus.FORBIDDEN.value(), "无权限执行此操作"));
    }

    @GetMapping
    public AjaxResult<Overview> overview(@RequestHeader(value = "Authorization", required = false) String token) {
        authorize(token);
        var regionCodes = deviceRegionCodes();
        var rows = data.query("""
            SELECT d.device_id, d.name, d.type, d.status, d.extend AS device_extend,
                   p.longitude, p.latitude, p.position_time, p.create_time, p.extend AS position_extend
            FROM tb_device d
            LEFT JOIN tb_device_position p ON p.id = (
                SELECT p2.id FROM tb_device_position p2 WHERE p2.device_id = d.device_id
                ORDER BY p2.position_time DESC, p2.id DESC LIMIT 1)
            WHERE (d.type IN (1, 2) AND LENGTH(d.device_id) = 20)
               OR (d.type = 3 AND SUBSTRING(d.device_id, 1, 6) = 'onvif-' AND EXISTS (
                    SELECT 1 FROM tb_onvif_device o WHERE o.id = SUBSTRING(d.device_id, 7)
               ))
            ORDER BY d.device_id LIMIT 500
            """, (rs, n) -> fromRow(rs, regionCodes));
        var config = settings.current();
        return AjaxResult.success(new Overview(config.ready() ? config.webKey() : "", datum, bindings, rows));
    }

    @GetMapping("/position-at")
    public AjaxResult<Pin> at(@RequestHeader(value = "Authorization", required = false) String token,
                             @RequestParam("source") String source, @RequestParam("millis") long millis) {
        authorize(token);
        String device = bindings.get(source);
        if (device == null || StartupExampleIdentity.gbDevice(device) || millis < 0 || millis > System.currentTimeMillis()+60_000L) {
            return AjaxResult.success((Pin) null);
        }
        var receivedBy = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
        var rows = data.query("""
            SELECT d.device_id, d.name, d.type, d.status, d.extend AS device_extend,
                   p.longitude, p.latitude, p.position_time, p.create_time, p.extend AS position_extend
            FROM tb_device_position p JOIN tb_device d ON d.device_id = p.device_id
            WHERE p.device_id = ? AND p.create_time <= ?
            ORDER BY p.position_time DESC, p.id DESC LIMIT 1
            """, setter -> {
            setter.setString(1, device);
            setter.setObject(2, receivedBy);
        }, (rs, n) -> fromRow(rs, Map.of()));
        return AjaxResult.success(rows.isEmpty() ? null : rows.get(0));
    }

    /** Use only explicit channel assignments which agree on one region for a device. */
    private Map<String, Set<String>> deviceRegionCodes() {
        var result = new HashMap<String, Set<String>>();
        var settings = regionBindings.settings();
        if (settings != null && regions.version().equals(settings.regionVersion())) {
            for (var binding : settings.bindings()) {
                result.computeIfAbsent(binding.deviceId(), key -> new HashSet<>()).add(binding.regionCode());
            }
        }
        return result;
    }

    private Pin fromRow(ResultSet rs, Map<String, Set<String>> regionCodes) throws SQLException {
        String deviceId = rs.getString("device_id");
        var history = StartupOfflineDeviceExamples.readHistory(deviceId, rs.getString("device_extend"));
        boolean startup = !history.isEmpty();
        boolean seededPosition = startup && StartupOfflineDeviceExamples.seededLocation(rs.getString("position_extend"));
        boolean onvif = rs.getInt("type") == 3;
        String reportedAt = time(rs, "position_time", seededPosition);
        String receivedAt = time(rs, "create_time", seededPosition);
        var assigned = new HashSet<>(regionCodes.getOrDefault(deviceId, Set.of()));
        if (onvif) assigned.addAll(regionCodes.getOrDefault(deviceId.substring(6), Set.of()));
        String regionCode = assigned.size() == 1 ? assigned.iterator().next()
            : assigned.isEmpty() && seededPosition ? StartupOfflineDeviceExamples.seededRegion(deviceId) : null;
        return new Pin(deviceId, rs.getString("name"), rs.getInt("status"),
            coordinates(rs.getString("longitude"), rs.getString("latitude")), reportedAt,
            receivedAt, seededPosition ? "GCJ02" : datum, onvif ? "ONVIF" : "GB28181",
            onvif ? deviceId.substring(6) : null, startup, history, regions.administrativePath(regionCode));
    }

    private static String time(ResultSet rs, String column, boolean canonical) throws SQLException {
        if (!canonical) return rs.getString(column);
        var timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant().toString();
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
                      String receivedAt, String coordinateSystem, String protocol, String onvifId,
                      boolean startupExample, List<History> startupHistory, List<RegionLabel> regionPath) {}
    public record Overview(String webKey, String coordinateSystem, Map<String,String> bindings, List<Pin> devices) {}
}
