package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.lunasaw.gbproxy.server.api.ingress.GbAlarmReceipt;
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
 *   <li>A receipt must already identify an authenticated parent and one precise generation.
 *       Current inventory checks may veto that identity, never select a replacement.</li>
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
        GbAlarmReceipt receipt = event.ingress() instanceof GbRegistrationBindings.Alarm alarm ? alarm.receipt() : null;
        if (receipt == null || receipt.receivedAt() == null || receipt.session() == null || receipt.binding() == null) {
            return reject(DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE, null,
                receipt == null || receipt.receivedAt() == null ? clock.millis() : receipt.receivedAt().toEpochMilli(),
                "verified GB28181 ingress binding unavailable");
        }
        if (!GB_MOTION_METHOD.equals(trimmed(receipt.alarmMethod()))
                || !GB_MOTION_NESTED_TYPE.equals(trimmed(receipt.alarmType()))) {
            return Optional.empty();
        }

        String receivedAtUtc30 = clockValidator.formatUtc30(receipt.receivedAt());
        long receivedMs = clockValidator.toUnixMillisTruncated(receivedAtUtc30);
        ResolvedEventSource resolved = GbRegistrationBindings.boundSource(receipt);
        String packetDeviceId = receipt.deviceId();
        if (resolved == null || !Objects.equals(event.deviceId(), packetDeviceId)) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, null, receivedMs, "invalid or stale SIP registration");
        }
        var site = eventSourceRegistry.currentSiteId();
        if (site.isEmpty()) {
            return reject(DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE, resolved, receivedMs,
                "GB28181 site identity unavailable");
        }
        if (!site.get().equals(resolved.siteId()) || !"GB28181".equals(resolved.protocol())
                || !hasUniqueOwner(resolved, packetDeviceId)
                || eventSourceRegistry.resolveEventSource(resolved.deviceId(), resolved.channelId(),
                    resolved.registrationId(), resolved.channelRegistrationId()).filter(resolved::equals).isEmpty()) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, resolved, receivedMs,
                "bound GB28181 generation or unique ownership changed");
        }

        String deviceName = resolveDeviceName(resolved.deviceId());
        String channelName = resolved.channelId() == null ? null : resolveChannelName(resolved.deviceId(), resolved.channelId());
        String sn = trimmed(receipt.sn());
        String alarmTime = trimmed(receipt.alarmTime());
        String alarmPriority = trimmed(receipt.alarmPriority());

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
            .dedupStrategy(DeviceEventDedupStrategyEnum.GB1)
            .captureEpoch(1L)
            .subscriptionEpoch(null)
            .receivedAt(receivedAtUtc30)
            .rawOccurredAt(alarmTime)
            .description(null)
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

    private Optional<DeviceSignal> reject(DeviceEventDiagnosticCode code, ResolvedEventSource source,
                                           long receivedMs, String reason) {
        diagnostics.record(code, source == null ? null : source.siteId(), source == null ? null : source.registrationId(),
            DeviceEventProtocolEnum.GB28181, receivedMs, null, null, null, reason);
        return Optional.empty();
    }

    private boolean hasUniqueOwner(ResolvedEventSource bound, String packetId) {
        if (deviceChannelManager == null || packetId == null) {
            return false;
        }
        List<DeviceChannelDTO> candidates = deviceChannelManager.listByChannelId(packetId);
        if (candidates == null) {
            return false;
        }
        if (bound.channelId() == null) {
            return candidates.isEmpty();
        }
        if (candidates.size() != 1 || candidates.get(0) == null
                || !bound.deviceId().equals(candidates.get(0).getDeviceId())
                || !packetId.equals(candidates.get(0).getChannelId())) {
            return false;
        }
        // The same XML identifier must not also name another device.
        return eventSourceRegistry.resolveCurrentEventSource("GB28181", packetId, null).isEmpty();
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

    private static String trimmed(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
