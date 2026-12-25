package io.github.lunasaw.voglander.client.domain.event;

import java.util.Objects;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventSignalOutcomeEnum;

/**
 * Outcome returned by {@link io.github.lunasaw.voglander.client.service.event.DeviceSignalIngestPort}.
 */
public record DeviceSignalIngestResult(
    Status status,
    DeviceEventSignalOutcomeEnum outcome,
    String sourceId,
    String eventId,
    Long eventRevision,
    String eventStatus,
    Long captureEpoch,
    DeviceEventDiagnosticCode diagnosticCode,
    String reason
) {
    public enum Status {
        ACCEPTED,
        DUPLICATE,
        REJECTED,
        RETRYABLE_FAILURE
    }

    public DeviceSignalIngestResult {
        Objects.requireNonNull(status, "status must not be null");
    }

    public static DeviceSignalIngestResult accepted(DeviceEventSignalOutcomeEnum outcome,
                                                    String sourceId,
                                                    String eventId,
                                                    Long eventRevision,
                                                    String eventStatus,
                                                    Long captureEpoch,
                                                    DeviceEventDiagnosticCode warningCode,
                                                    String reason) {
        return new DeviceSignalIngestResult(
            Status.ACCEPTED, outcome, sourceId, eventId, eventRevision, eventStatus, captureEpoch, warningCode, reason);
    }

    public static DeviceSignalIngestResult duplicate(DeviceEventSignalOutcomeEnum outcome,
                                                     String sourceId,
                                                     String eventId,
                                                     Long eventRevision,
                                                     Long captureEpoch) {
        return new DeviceSignalIngestResult(
            Status.DUPLICATE, outcome, sourceId, eventId, eventRevision, null, captureEpoch, null, null);
    }

    public static DeviceSignalIngestResult rejected(DeviceEventDiagnosticCode diagnosticCode, String reason) {
        return new DeviceSignalIngestResult(
            Status.REJECTED, null, null, null, null, null, null, diagnosticCode, reason);
    }

    public static DeviceSignalIngestResult retryableFailure(String reason) {
        return new DeviceSignalIngestResult(
            Status.RETRYABLE_FAILURE, null, null, null, null, null, null, null, reason);
    }
}
