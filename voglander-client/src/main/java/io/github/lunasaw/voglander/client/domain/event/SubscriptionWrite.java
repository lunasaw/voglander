package io.github.lunasaw.voglander.client.domain.event;

import java.time.Instant;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;

/** The source and its registration have already been resolved under the event transaction's locks. */
public record SubscriptionWrite(
    SubscriptionPermit permit,
    ResolvedEventSource source,
    Lookup lookup,
    String topicLocalPath,
    DeviceEventGapReasonEnum gapReason,
    Instant processingTime
) {
    public sealed interface Lookup permits NewSource, StoredSource {
        String fingerprint();
    }

    /** Only for a first observation, never interpreted as a source ID. */
    public record NewSource(String fingerprint) implements Lookup {}

    /** An existing source must match by ID and fingerprint. */
    public record StoredSource(String sourceId, String fingerprint) implements Lookup {}

    /** Production reads checkedAt from the database on every check, including before commit. */
    public record Window(String epoch, Instant checkedAt, Instant expiresAt) {
        public boolean current(String expectedEpoch) {
            return epoch.equals(expectedEpoch) && checkedAt.isBefore(expiresAt);
        }

        public boolean allows(String expectedEpoch, Instant receivedAt) {
            return current(expectedEpoch) && receivedAt.isBefore(expiresAt);
        }
    }
}
