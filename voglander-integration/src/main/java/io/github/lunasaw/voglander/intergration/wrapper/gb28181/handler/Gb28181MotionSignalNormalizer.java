package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.service.event.EventSourceRegistry;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.DeviceEventClockValidator;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;

/**
 * Normalizes inbound GB28181 {@code Notify.Alarm} {@link DeviceEvent} envelopes into V1
 * {@link DeviceSignal} inputs for {@code motion.detected}.
 * <p>
 * Strictly enforces:
 * <ul>
 *   <li>Only {@code Notify.Alarm} with {@code AlarmMethod=5} AND nested {@code Info.AlarmType=2} enters V1
 *       (top-level-only {@code alarmType=2}, missing {@code Info}, or other methods/types are ignored).</li>
 *   <li>Handles {@code Sip-Proxy 1.8.10} NVR sub-channel disambiguation where {@code <DeviceID>} may carry
 *       the channel ID; rejects unowned or ambiguous (>1 parent device) channels with {@code SOURCE_DRIFT}.</li>
 *   <li>Sets {@code description = null} under {@code Sip-Proxy 1.8.10}, {@code sourceKey = null}, and
 *       {@code originalType = "GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2"}.</li>
 * </ul>
 */
@Component
public class Gb28181MotionSignalNormalizer {

    private static final String GB_MOTION_METHOD = "5";
    private static final String GB_MOTION_NESTED_TYPE = "2";

    private final EventSourceRegistry eventSourceRegistry;
    private final DeviceManager deviceManager;
    private final DeviceChannelManager deviceChannelManager;
    private final DeviceEventClockValidator clockValidator;
    private final DeviceEventDiagnostics diagnostics;
    private final Clock clock;

    @Autowired
    public Gb28181MotionSignalNormalizer(EventSourceRegistry eventSourceRegistry,
                                         DeviceManager deviceManager,
                                         DeviceChannelManager deviceChannelManager,
                                         DeviceEventClockValidator clockValidator,
                                         DeviceEventDiagnostics diagnostics) {
        this(eventSourceRegistry, deviceManager, deviceChannelManager, clockValidator, diagnostics, Clock.systemUTC());
    }

    public Gb28181MotionSignalNormalizer(EventSourceRegistry eventSourceRegistry,
                                         DeviceManager deviceManager,
                                         DeviceChannelManager deviceChannelManager,
                                         DeviceEventClockValidator clockValidator,
                                         DeviceEventDiagnostics diagnostics,
                                         Clock clock) {
        this.eventSourceRegistry = Objects.requireNonNull(eventSourceRegistry, "eventSourceRegistry must not be null");
        this.deviceManager = deviceManager;
        this.deviceChannelManager = deviceChannelManager;
        this.clockValidator = Objects.requireNonNull(clockValidator, "clockValidator must not be null");
        this.diagnostics = Objects.requireNonNull(diagnostics, "diagnostics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Normalizes a {@code Notify.Alarm} {@link DeviceEvent} into a V1 {@link DeviceSignal},
     * or returns {@link Optional#empty()} if the packet is not a V1 motion detection alarm
     * or fails ownership / registration resolution (recording sanitized diagnostics when rejected).
     */
    public Optional<DeviceSignal> normalize(DeviceEvent event) {
        if (event == null || !"gb28181".equalsIgnoreCase(event.protocol())
                || !"Notify".equals(event.group()) || !"Alarm".equals(event.name())) {
            return Optional.empty();
        }
        Map<String, Object> payload = event.payload();
        if (payload == null || payload.isEmpty()) {
            return Optional.empty();
        }

        String cmdType = trimmed(firstValue(payload, "cmdType", "CmdType"));
        if (cmdType != null && !"Alarm".equals(cmdType)) {
            return Optional.empty();
        }

        // Strict V1 filter: AlarmMethod=5 AND nested Info.AlarmType=2 (NEVER top-level alarmType).
        String alarmMethod = trimmed(firstValue(payload, "alarmMethod", "AlarmMethod"));
        String nestedAlarmType = extractNestedAlarmType(payload);
        if (!GB_MOTION_METHOD.equals(alarmMethod) || !GB_MOTION_NESTED_TYPE.equals(nestedAlarmType)) {
            return Optional.empty();
        }

        Instant receivedInstant = clock.instant();
        String receivedAtUtc30 = clockValidator.formatUtc30(receivedInstant);
        long receivedMs = clockValidator.toUnixMillisTruncated(receivedAtUtc30);

        Optional<String> siteOpt = eventSourceRegistry.currentSiteId();
        if (siteOpt.isEmpty()) {
            diagnostics.record(DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE,
                null, null, DeviceEventProtocolEnum.GB28181, receivedMs,
                null, null, null, "siteId unavailable during GB28181 motion normalization");
            return Optional.empty();
        }
        String siteId = siteOpt.get();

        String packetDeviceId = firstNonBlank(
            trimmed(firstValue(payload, "deviceId", "DeviceID")),
            trimmed(event.deviceId())
        );
        if (packetDeviceId == null) {
            diagnostics.record(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                siteId, null, DeviceEventProtocolEnum.GB28181, receivedMs,
                null, null, null, "missing packet DeviceID in GB28181 Notify.Alarm");
            return Optional.empty();
        }

        Optional<ResolvedEventSource> resolvedOpt = disambiguateOwnership(siteId, packetDeviceId, receivedMs);
        if (resolvedOpt.isEmpty()) {
            return Optional.empty();
        }
        ResolvedEventSource resolved = resolvedOpt.get();

        String deviceName = resolveDeviceName(resolved.deviceId());
        String channelName = resolved.channelId() == null
            ? null
            : resolveChannelName(resolved.deviceId(), resolved.channelId());

        String sn = trimmed(firstValue(payload, "sn", "SN"));
        String alarmTime = trimmed(firstValue(payload, "alarmTime", "AlarmTime"));
        String alarmPriority = trimmed(firstValue(payload, "alarmPriority", "AlarmPriority"));

        String explicitNotificationId = trimmed(firstValue(payload, "sourceNotificationId"));
        String explicitNotificationScope = trimmed(firstValue(payload, "sourceNotificationScope"));
        DeviceEventDedupStrategyEnum strategy = (explicitNotificationId != null && explicitNotificationScope != null)
            ? DeviceEventDedupStrategyEnum.ID1
            : DeviceEventDedupStrategyEnum.GB1;

        List<NameValuePair> attrs = new ArrayList<>(4);
        attrs.add(new NameValuePair("AlarmMethod", GB_MOTION_METHOD));
        attrs.add(new NameValuePair("AlarmType", GB_MOTION_NESTED_TYPE));
        if (sn != null) {
            attrs.add(new NameValuePair("SN", sn));
        }
        if (alarmPriority != null) {
            attrs.add(new NameValuePair("AlarmPriority", alarmPriority));
        }

        DeviceSignal signal = DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.GB28181)
            .siteId(resolved.siteId())
            .deviceId(resolved.deviceId())
            .channelId(resolved.channelId())
            .registrationId(resolved.registrationId())
            .channelRegistrationId(resolved.channelRegistrationId())
            .authVersion(resolved.authVersion())
            .deviceName(deviceName)
            .channelName(channelName)
            .eventType(DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE)
            .originalType(DeviceEventCanonicalCodec.GB_ORIGINAL_TYPE)
            .signalType(DeviceSignalTypeEnum.TRIGGER)
            .active(null)
            .dedupStrategy(strategy)
            .captureEpoch(1L)
            .subscriptionEpoch(null)
            .receivedAt(receivedAtUtc30)
            .rawOccurredAt(alarmTime)
            .sourceNotificationId(explicitNotificationId)
            .sourceNotificationScope(explicitNotificationScope)
            .description(null) // Sip-Proxy 1.8.10 DeviceAlarmNotify does not bind <AlarmDescription>.
            .sourceLevel(alarmPriority)
            .topicNamespaceUri(null)
            .topicLocalPath(DeviceEventCanonicalCodec.GB_TOPIC_LOCAL_PATH)
            .gbPacketDeviceId(packetDeviceId)
            .gbSn(sn)
            .gbAlarmMethod(GB_MOTION_METHOD)
            .gbAlarmType(GB_MOTION_NESTED_TYPE)
            .diagnosticAttributes(attrs)
            .build();

        return Optional.of(signal);
    }

    /**
     * Disambiguates {@code Sip-Proxy 1.8.10} XML {@code <DeviceID>} into an active GB28181
     * {@link ResolvedEventSource} (either unique channel ownership or device-level source).
     * Rejects unowned or multi-parent ambiguous channels with {@code SOURCE_DRIFT}.
     */
    private Optional<ResolvedEventSource> disambiguateOwnership(String siteId,
                                                                String packetDeviceId,
                                                                long receivedMs) {
        List<ResolvedEventSource> channelMatches = new ArrayList<>();
        if (deviceChannelManager != null) {
            List<DeviceChannelDTO> candidates = deviceChannelManager.listByChannelId(packetDeviceId);
            if (candidates != null && !candidates.isEmpty()) {
                Set<String> parentDeviceIds = new LinkedHashSet<>();
                for (DeviceChannelDTO ch : candidates) {
                    if (ch != null && ch.getDeviceId() != null && !ch.getDeviceId().isBlank()) {
                        parentDeviceIds.add(ch.getDeviceId());
                    }
                }
                if (parentDeviceIds.size() > 1) {
                    diagnostics.record(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                        siteId, null, DeviceEventProtocolEnum.GB28181, receivedMs,
                        null, null, null, "ambiguous GB28181 channel ownership across multiple parent devices");
                    return Optional.empty();
                }
                for (String parentDeviceId : parentDeviceIds) {
                    eventSourceRegistry.resolveCurrentEventSource(
                            DeviceEventProtocolEnum.GB28181.name(), parentDeviceId, packetDeviceId)
                        .ifPresent(channelMatches::add);
                }
            }
        }

        Optional<ResolvedEventSource> deviceMatch = eventSourceRegistry.resolveCurrentEventSource(
            DeviceEventProtocolEnum.GB28181.name(), packetDeviceId, null);

        if (channelMatches.size() > 1) {
            diagnostics.record(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                siteId, null, DeviceEventProtocolEnum.GB28181, receivedMs,
                null, null, null, "ambiguous GB28181 channel ownership across multiple parent devices");
            return Optional.empty();
        }
        if (channelMatches.size() == 1) {
            ResolvedEventSource channelSource = channelMatches.get(0);
            if (deviceMatch.isPresent() && !deviceMatch.get().deviceId().equals(channelSource.deviceId())) {
                diagnostics.record(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                    siteId, null, DeviceEventProtocolEnum.GB28181, receivedMs,
                    null, null, null, "ambiguous GB28181 identifier matches both channel and distinct device");
                return Optional.empty();
            }
            return Optional.of(channelSource);
        }
        if (deviceMatch.isPresent()) {
            return deviceMatch;
        }

        diagnostics.record(DeviceEventDiagnosticCode.SOURCE_DRIFT,
            siteId, null, DeviceEventProtocolEnum.GB28181, receivedMs,
            null, null, null, "unowned or unregistered GB28181 device/channel identifier");
        return Optional.empty();
    }

    private String resolveDeviceName(String deviceId) {
        if (deviceManager == null || deviceId == null) {
            return null;
        }
        try {
            DeviceDTO dto = deviceManager.getByDeviceId(deviceId);
            return dto == null ? null : trimmed(dto.getName());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private String resolveChannelName(String deviceId, String channelId) {
        if (deviceChannelManager == null || deviceId == null || channelId == null) {
            return null;
        }
        try {
            DeviceChannelDTO dto = deviceChannelManager.getDtoByDeviceId(deviceId, channelId);
            return dto == null ? null : trimmed(dto.getName());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String extractNestedAlarmType(Map<String, Object> payload) {
        Object infoObj = firstValue(payload, "info", "Info");
        if (infoObj == null) {
            return null;
        }
        if (infoObj instanceof DeviceAlarmNotify.AlarmInfo alarmInfo) {
            return trimmed(alarmInfo.getAlarmType());
        }
        if (infoObj instanceof Map<?, ?> infoMap) {
            Object raw = infoMap.containsKey("alarmType") ? infoMap.get("alarmType") : infoMap.get("AlarmType");
            return trimmed(raw);
        }
        return null;
    }

    private static Object firstValue(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object v = map.get(key);
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static String trimmed(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null ? a : b;
    }
}
