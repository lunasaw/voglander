package io.github.lunasaw.voglander.service.event;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;

/**
 * Explicit fail-closed gate for formal ONVIF V1 {@code motion.detected} ingestion (§02, Backend Plan §一.2).
 * <p>
 * Remains strictly closed and records {@link DeviceEventDiagnosticCode#LOSSLESS_INPUT_UNAVAILABLE}
 * until {@code Onvif-Proxy} provides lossless ordered {@code Source}/{@code Key}/{@code Data} pairs
 * (without silent 64-item truncation or Map overwrites) and {@code GetEventProperties} namespace binding (PR-7).
 */
@Component
public class OnvifV1IngestionGate {

    public static final String GATE_REASON =
        "ONVIF V1 formal ingestion disabled: Onvif-Proxy lossless ordered pairs and GetEventProperties unavailable";

    public record GateDecision(
        boolean enabled,
        DeviceEventDiagnosticCode diagnosticCode,
        String reason
    ) {}

    private final DeviceEventDiagnostics diagnostics;
    private final Clock clock;

    @Autowired
    public OnvifV1IngestionGate(DeviceEventDiagnostics diagnostics) {
        this(diagnostics, Clock.systemUTC());
    }

    public OnvifV1IngestionGate(DeviceEventDiagnostics diagnostics, Clock clock) {
        this.diagnostics = Objects.requireNonNull(diagnostics, "diagnostics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public boolean isFormalOnvifV1Enabled() {
        return false;
    }

    public GateDecision checkEnablement(String siteId, String registrationId) {
        return checkEnablement(siteId, registrationId, clock.instant());
    }

    public GateDecision checkEnablement(String siteId, String registrationId, Instant now) {
        long nowMs = (now == null ? clock.instant() : now).toEpochMilli();
        diagnostics.record(
            DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE,
            siteId,
            registrationId,
            DeviceEventProtocolEnum.ONVIF,
            nowMs,
            null,
            null,
            null,
            GATE_REASON
        );
        return new GateDecision(false, DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE, GATE_REASON);
    }

    public void assertEnabledOrThrow(String siteId, String registrationId) {
        GateDecision decision = checkEnablement(siteId, registrationId);
        if (!decision.enabled()) {
            throw new IllegalStateException(decision.diagnosticCode().name() + ": " + decision.reason());
        }
    }
}
