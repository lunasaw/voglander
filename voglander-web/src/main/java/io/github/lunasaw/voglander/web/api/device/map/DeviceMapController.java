package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.RegionLabel;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples;
import io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples.History;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Device positions are independent of whether the synthetic evidence plugin is installed. */
@RestController
@RequestMapping("/api/v1/device-map")
@ConditionalOnProperty(name = "voglander.device-map.enabled", havingValue = "true")
public class DeviceMapController {
    private final AuthService auth;
    private final DevicePositionQueryManager positions;
    private final AmapBusinessSettings settings;
    private final String datum;
    private final ImageCollectionRegionService regionBindings;
    private final TianyanRegionCatalog regions;
    private final Map<String, String> bindings;

    @Autowired
    public DeviceMapController(AuthService auth, DevicePositionQueryManager positions,
            AmapBusinessSettings settings, ImageCollectionRegionService regionBindings, TianyanRegionCatalog regions,
            @Value("${voglander.device-map.coordinate-system:UNKNOWN}") String datum,
            @Value("${voglander.device-map.evidence-bindings:}") String configuredBindings) {
        this.auth = auth;
        this.positions = positions;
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
        var rows = positions.overview(DeviceMapController::seededLocation).stream()
            .map(position -> toPin(position, regionCodes)).toList();
        var config = settings.current();
        return AjaxResult.success(new Overview(config.ready() ? config.webKey() : "", datum, bindings, rows));
    }

    @GetMapping("/position-at")
    public AjaxResult<Pin> at(@RequestHeader(value = "Authorization", required = false) String token,
                             @RequestParam("source") String source, @RequestParam("millis") long millis) {
        authorize(token);
        var position = positions.receivedBy(bindings.get(source), millis, DeviceMapController::seededLocation);
        return AjaxResult.success(position == null ? null : toPin(position, Map.of()));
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

    private static boolean seededLocation(String id, String deviceExtend, String positionExtend) {
        return !StartupOfflineDeviceExamples.readHistory(id, deviceExtend).isEmpty()
            && StartupOfflineDeviceExamples.seededLocation(positionExtend);
    }

    private Pin toPin(DevicePositionQueryManager.MapPosition position, Map<String, Set<String>> regionCodes) {
        String deviceId = position.deviceId();
        var history = StartupOfflineDeviceExamples.readHistory(deviceId, position.deviceExtend());
        var assigned = new HashSet<>(regionCodes.getOrDefault(deviceId, Set.of()));
        if (position.onvifId() != null) assigned.addAll(regionCodes.getOrDefault(position.onvifId(), Set.of()));
        String regionCode = assigned.size() == 1 ? assigned.iterator().next()
            : assigned.isEmpty() && position.seeded() ? StartupOfflineDeviceExamples.seededRegion(deviceId) : null;
        return new Pin(deviceId, position.name(), position.status(), raw(position.coordinates()),
            position.reportedAt(), position.receivedAt(), position.seeded() ? "GCJ02" : datum,
            position.onvifId() == null ? "GB28181" : "ONVIF", position.onvifId(), !history.isEmpty(), history,
            regions.administrativePath(regionCode));
    }

    static double[] coordinates(String lon, String lat) {
        return raw(DevicePositionQueryManager.coordinates(lon, lat));
    }

    private static double[] raw(DevicePositionQueryManager.Coordinates point) {
        return point == null ? null : new double[]{point.longitude(), point.latitude()};
    }

    public record Pin(String deviceId, String name, int status, double[] raw, String reportedAt,
                      String receivedAt, String coordinateSystem, String protocol, String onvifId,
                      boolean startupExample, List<History> startupHistory, List<RegionLabel> regionPath) {}
    public record Overview(String webKey, String coordinateSystem, Map<String,String> bindings, List<Pin> devices) {}
}
