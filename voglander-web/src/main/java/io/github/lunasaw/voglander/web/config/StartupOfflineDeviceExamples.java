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
    private static final Instant START = Instant.parse("2026-01-15T01:00:00Z");

    static final List<Example> GB = List.of(
        gb(GB_DEVICE_IDS.get(0), "00000000001320009101", "01", 0),
        gb(GB_DEVICE_IDS.get(1), "00000000001320009102", "02", 1),
        gb(GB_DEVICE_IDS.get(2), "00000000001320009103", "03", 2));
    static final List<Example> ONVIF = List.of(
        onvif("d3c1e581-3082-4824-895b-7feafd090101", "01", 3),
        onvif("d3c1e581-3082-4824-895b-7feafd090102", "02", 4),
        onvif("d3c1e581-3082-4824-895b-7feafd090103", "03", 5));

    private StartupOfflineDeviceExamples() {}

    public record History(String kind, String at, String summary) {}

    record Example(String deviceId, String registryId, String address, String channelId, String name,
                   Instant seenAt, List<History> history) {
        String metadata() {
            return JSON.toJSONString(Map.of("startupSource", SOURCE, "startupHistory", history));
        }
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

    private static Example gb(String id, String channelId, String number, int hour) {
        var at = START.plusSeconds(hour * 3_600L);
        return new Example(id, null, null, channelId, "启动示例 · 国标 " + number, at.plusSeconds(95), List.of(
            event("REGISTER", at, 0, "模拟国标设备曾完成注册"),
            event("CATALOG", at, 30, "模拟目录同步，包含 1 个视频通道"),
            event("HEARTBEAT", at, 95, "模拟平台曾收到设备心跳"),
            event("OFFLINE", at, 300, "模拟心跳超时，设备进入离线状态")));
    }

    private static Example onvif(String id, String number, int hour) {
        var at = START.plusSeconds(hour * 3_600L);
        return new Example("onvif-" + id, id, "https://camera-" + number + ".startup-example.invalid/onvif/device_service",
            null, "启动示例 · ONVIF " + number, at.plusSeconds(41), List.of(
                event("DISCOVERY", at, 0, "模拟曾通过 ONVIF 发现设备"),
                event("CATALOG", at, 41, "模拟曾读取 ONVIF 媒体配置"),
                event("OFFLINE", at, 270, "模拟设备探测超时，设备进入离线状态")));
    }

    private static History event(String kind, Instant start, long offset, String summary) {
        return new History(kind, start.plusSeconds(offset).toString(), summary);
    }
}
