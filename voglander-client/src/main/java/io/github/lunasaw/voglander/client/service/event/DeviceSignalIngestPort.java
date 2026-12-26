package io.github.lunasaw.voglander.client.service.event;

import java.util.function.BooleanSupplier;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalGapControl;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;

/**
 * Inbound write port consumed by protocol adapters (e.g. {@code voglander-integration})
 * and implemented by {@code DeviceEventManager} in {@code voglander-manager}.
 */
public interface DeviceSignalIngestPort {

    /**
     * Validates, deduplicates, orders, and commits a normalized protocol signal in a single local transaction.
     */
    DeviceSignalIngestResult ingest(DeviceSignal signal);

    /** The in-process admission guard is checked again after acquiring write locks, including on retries. */
    default DeviceSignalIngestResult ingestWhileCurrent(DeviceSignal signal, BooleanSupplier admission) {
        if (!admission.getAsBoolean()) {
            return DeviceSignalIngestResult.rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, "ingress no longer current");
        }
        return ingest(signal);
    }

    /**
     * Processes an independent observation-gap control input ({@code OFFLINE}, {@code DELETED},
     * {@code SUBSCRIPTION_LOST}, {@code OBSERVATION_GAP}) without writing {@code tb_event_signal}.
     */
    DeviceSignalIngestResult recordGap(DeviceSignalGapControl gapControl);
}
