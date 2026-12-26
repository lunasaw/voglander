package io.github.lunasaw.voglander.service.event;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.event.EventRegistrationSnapshot;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;

/** Local approvals are a prerequisite. Only the system client can bind capabilities to a lease. */
@Component
@EnableConfigurationProperties(OnvifCollectionProperties.class)
public class OnvifV1IngestionGate {
    public static final String GATE_REASON = "Formal ONVIF ingestion disabled or registration not approved";

    public record GateDecision(boolean enabled, DeviceEventDiagnosticCode diagnosticCode, String reason) {}

    private final DeviceEventDiagnostics diagnostics;
    private final Clock clock;
    private final EventRegistrationIdentityManager registry;
    private final OnvifCollectionProperties properties;

    @Autowired
    public OnvifV1IngestionGate(DeviceEventDiagnostics diagnostics, EventRegistrationIdentityManager registry,
                                OnvifCollectionProperties properties) {
        this(diagnostics, Clock.systemUTC(), registry, properties);
    }

    public OnvifV1IngestionGate(DeviceEventDiagnostics diagnostics) {
        this(diagnostics, Clock.systemUTC());
    }

    public OnvifV1IngestionGate(DeviceEventDiagnostics diagnostics, Clock clock) {
        this(diagnostics, clock, null, OnvifCollectionProperties.disabled());
    }

    public OnvifV1IngestionGate(DeviceEventDiagnostics diagnostics, Clock clock,
                                EventRegistrationIdentityManager registry, OnvifCollectionProperties properties) {
        this.diagnostics = Objects.requireNonNull(diagnostics);
        this.clock = Objects.requireNonNull(clock);
        this.registry = registry;
        this.properties = Objects.requireNonNull(properties);
    }

    public boolean isFormalOnvifV1Enabled() {
        return properties.enabled() && properties.devices().stream().anyMatch(t -> approved(t).isPresent());
    }

    boolean maintains(String siteId) {
        return registry != null && siteId != null && siteId.equals(properties.siteId())
            && registry.currentSiteId().filter(siteId::equals).isPresent();
    }

    Optional<EventRegistrationSnapshot> approved(Target target) {
        if (!properties.enabled() || registry == null || target == null || !properties.devices().contains(target)) {
            return Optional.empty();
        }
        return registry.currentSnapshot("ONVIF", target.deviceId()).filter(binding -> {
            var device = binding.device();
            return device.siteId().equals(properties.siteId()) && device.registrationId().equals(target.registrationId())
                && device.authVersion() == target.authVersion() && device.deviceId().equals(target.deviceId())
                && (binding.channels().isEmpty() || !target.channels().isEmpty() || target.permitsUnmappedDevice())
                && target.channels().stream().allMatch(c -> binding.channels().stream().anyMatch(ch ->
                    ch.channelId().equals(c.channelId()) && ch.channelRegistrationId().equals(c.registrationId())
                        && ch.authVersion() == c.authVersion()));
        });
    }

    public GateDecision checkEnablement(String siteId, String registrationId) {
        return checkEnablement(siteId, registrationId, clock.instant());
    }

    public GateDecision checkEnablement(String siteId, String registrationId, Instant now) {
        if (properties.enabled() && properties.siteId().equals(siteId)
                && properties.devices().stream().filter(t -> t.registrationId().equals(registrationId))
                    .anyMatch(t -> approved(t).isPresent())) {
            return new GateDecision(true, null, null);
        }
        long nowMs = (now == null ? clock.instant() : now).toEpochMilli();
        diagnostics.record(DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE, siteId, registrationId,
            DeviceEventProtocolEnum.ONVIF, nowMs, null, null, null, GATE_REASON);
        return new GateDecision(false, DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE, GATE_REASON);
    }

    public void assertEnabledOrThrow(String siteId, String registrationId) {
        GateDecision decision = checkEnablement(siteId, registrationId);
        if (!decision.enabled()) {
            throw new IllegalStateException(decision.diagnosticCode().name() + ": " + decision.reason());
        }
    }
}
