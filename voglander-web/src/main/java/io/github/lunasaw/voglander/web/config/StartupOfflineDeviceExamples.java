package io.github.lunasaw.voglander.web.config;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;

import static io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity.GB_DEVICE_IDS;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Reserved non-operational asset identities and durable display metadata for first-use inventory. */
public final class StartupOfflineDeviceExamples {
    static final int GB_TYPE = DeviceAgreementEnum.GB28181_IPC.getType();
    static final int ONVIF_TYPE = DeviceAgreementEnum.ONVIF_IPC.getType();
    static final String NO_NETWORK_IP = "0.0.0.0";
    static final String NO_SERVER = "startup-example";
    private static final String SOURCE = "STARTUP_DEVICE_EXAMPLE_V1";
    static final String LOCATION_SOURCE = "STARTUP_DEVICE_EXAMPLE_POSITION_V1";
    private static final Instant START = Instant.parse("2026-01-15T01:00:00Z");

    static final List<Example> GB = List.of(
        gb(GB_DEVICE_IDS.get(0), "00000000001320009101", "01", 0, "121.4893", "31.2377"),
        gb(GB_DEVICE_IDS.get(1), "00000000001320009102", "02", 1, "121.5023", "31.2427"),
        gb(GB_DEVICE_IDS.get(2), "00000000001320009103", "03", 2, "121.4784", "31.2304"));
    static final List<Example> ONVIF = List.of(
        onvif("d3c1e581-3082-4824-895b-7feafd090101", "01", 3, "121.4832", "31.2490"),
        onvif("d3c1e581-3082-4824-895b-7feafd090102", "02", 4, "121.4989", "31.2293"),
        onvif("d3c1e581-3082-4824-895b-7feafd090103", "03", 5, "121.5075", "31.2339"));

    private StartupOfflineDeviceExamples() {}

    public record History(String kind, String at, String summary) {}

    record Example(String deviceId, String registryId, String address, String channelId, String name,
                   Instant seenAt, List<History> history, String longitude, String latitude) {
        String metadata() {
            return JSON.toJSONString(Map.of("startupSource", SOURCE, "startupHistory", history));
        }

        String positionMetadata() {
            return JSON.toJSONString(Map.of("startupSource", LOCATION_SOURCE, "coordinateSystem", "GCJ02"));
        }
    }

    /** Only a deliberately seeded, persisted location can override the site's unknown device datum. */
    public static boolean seededLocation(String metadata) {
        if (metadata == null) return false;
        try {
            var value = JSON.parseObject(metadata);
            return value != null && LOCATION_SOURCE.equals(value.getString("startupSource"))
                && "GCJ02".equals(value.getString("coordinateSystem"));
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    /** Explicit labels for these synthetic points, not a rule for real device IDs or coordinates. */
    public static String seededRegion(String deviceId) {
        if (GB.get(0).deviceId().equals(deviceId) || GB.get(2).deviceId().equals(deviceId)) return "310101";
        if (GB.get(1).deviceId().equals(deviceId) || ONVIF.get(1).deviceId().equals(deviceId)
            || ONVIF.get(2).deviceId().equals(deviceId)) return "310115";
        return ONVIF.get(0).deviceId().equals(deviceId) ? "310000" : null;
    }

    public static boolean reservedOnvifEndpoint(String id, String address) {
        return ONVIF.stream().anyMatch(row -> row.registryId().equals(id) && row.address().equals(address));
    }

    public static List<History> readHistory(String deviceId, String metadata) {
        if (metadata == null
            || (GB.stream().noneMatch(row -> row.deviceId().equals(deviceId))
                && ONVIF.stream().noneMatch(row -> row.deviceId().equals(deviceId)))) {
            return List.of();
        }
        try {
            var payload = JSON.parseObject(metadata);
            if (payload == null || !SOURCE.equals(payload.getString("startupSource"))) return List.of();
            var entries = payload.getJSONArray("startupHistory");
            return entries == null ? List.of() : List.copyOf(entries.toJavaList(History.class));
        } catch (RuntimeException malformed) {
            // Preserve ordinary inventory/detail rendering if sample metadata was edited or corrupted.
            return List.of();
        }
    }

    private static Example gb(String id, String channelId, String number, int hour, String longitude, String latitude) {
        var at = START.plusSeconds(hour * 3_600L);
        return new Example(id, null, null, channelId, "启动示例 · 国标 " + number, at.plusSeconds(95), List.of(
            event("REGISTER", at, 0, "模拟国标设备曾完成注册"),
            event("CATALOG", at, 30, "模拟目录同步，包含 1 个视频通道"),
            event("HEARTBEAT", at, 95, "模拟平台曾收到设备心跳"),
            event("OFFLINE", at, 300, "模拟心跳超时，设备进入离线状态")), longitude, latitude);
    }

    private static Example onvif(String id, String number, int hour, String longitude, String latitude) {
        var at = START.plusSeconds(hour * 3_600L);
        return new Example("onvif-" + id, id, "https://camera-" + number + ".startup-example.invalid/onvif/device_service",
            null, "启动示例 · ONVIF " + number, at.plusSeconds(41), List.of(
                event("DISCOVERY", at, 0, "模拟曾通过 ONVIF 发现设备"),
                event("CATALOG", at, 41, "模拟曾读取 ONVIF 媒体配置"),
                event("OFFLINE", at, 270, "模拟设备探测超时，设备进入离线状态")), longitude, latitude);
    }

    private static History event(String kind, Instant start, long offset, String summary) {
        return new History(kind, start.plusSeconds(offset).toString(), summary);
    }
}
