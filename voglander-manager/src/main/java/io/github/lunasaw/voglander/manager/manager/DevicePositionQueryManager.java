package io.github.lunasaw.voglander.manager.manager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.function.Predicate;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore;

@Component
public class DevicePositionQueryManager {
    private final DevicePositionQueryStore store;

    public DevicePositionQueryManager(DevicePositionQueryStore store) {
        this.store = store;
    }

    @FunctionalInterface
    public interface SeededLocation {
        boolean matches(String deviceId, String deviceExtend, String positionExtend);
    }

    public record Coordinates(double longitude, double latitude) {}
    public record MapPosition(String deviceId, String name, int status, String deviceExtend, Coordinates coordinates,
                              String reportedAt, String receivedAt, boolean seeded, String onvifId) {}

    public List<MapPosition> overview(SeededLocation seeded) {
        return store.overview(canonical(seeded)).stream().map(DevicePositionQueryManager::mapPosition).toList();
    }

    /** The map is a record of what had arrived, even if the device clock was ahead. */
    public MapPosition receivedBy(String device, long millis, SeededLocation seeded) {
        if (device == null || StartupExampleIdentity.gbDevice(device) || millis < 0 || millis > System.currentTimeMillis() + 60_000L) {
            return null;
        }
        var limit = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
        var row = store.receivedBy(device, limit, canonical(seeded));
        return row == null ? null : mapPosition(row);
    }

    /** Vision evidence requires both the report and its arrival to precede or equal the frame time. */
    public Coordinates reportedAndReceivedBy(String device, Instant at) {
        var point = store.reportedAndReceivedBy(device, LocalDateTime.ofInstant(at, ZoneId.systemDefault()));
        return point == null ? null : coordinates(point.longitude(), point.latitude());
    }

    private static Predicate<DevicePositionQueryStore.Metadata> canonical(SeededLocation seeded) {
        return m -> seeded.matches(m.deviceId(), m.deviceExtend(), m.positionExtend());
    }

    private static MapPosition mapPosition(DevicePositionQueryStore.Row row) {
        var metadata = row.metadata();
        return new MapPosition(metadata.deviceId(), row.name(), row.status(), metadata.deviceExtend(),
            coordinates(row.point().longitude(), row.point().latitude()), row.reportedAt(), row.receivedAt(),
            row.canonical(), row.type() == 3 ? metadata.deviceId().substring(6) : null);
    }

    public static Coordinates coordinates(String lon, String lat) {
        if (lon == null || lat == null) return null;
        try {
            double x = Double.parseDouble(lon);
            double y = Double.parseDouble(lat);
            if (!Double.isFinite(x) || !Double.isFinite(y) || Math.abs(x) > 180 || Math.abs(y) > 90
                || (x == 0 && y == 0)) return null;
            return new Coordinates(x, y);
        } catch (NumberFormatException malformed) {
            return null;
        }
    }
}
