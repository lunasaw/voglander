package io.github.lunasaw.voglander.client.domain.event;

import java.time.Instant;
import java.util.Objects;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;

/**
 * An immutable fencing token for one system subscription. This is an internal value, never a web model.
 * Possession alone conveys no rights. The current database row and registration must still match.
 */
public record SubscriptionPermit(
    String siteId,
    String registrationId,
    String deviceId,
    String holderNodeId,
    long generation,
    long version,
    long authVersion,
    Instant expiresAt,
    State state,
    int topicMask,
    String policyDigest,
    DeviceEventGapReasonEnum gapReason
) {
    public enum State {
        GAPPING, STARTING, ACTIVE, RELEASED
    }

    public SubscriptionPermit {
        Objects.requireNonNull(siteId);
        Objects.requireNonNull(deviceId);
        Objects.requireNonNull(state);
        Objects.requireNonNull(expiresAt);
        if (holderNodeId == null || !holderNodeId.matches("[a-zA-Z0-9._-]{1,128}")
                || registrationId == null || !registrationId.matches("[0-9a-f]{32}")
                || policyDigest == null || !policyDigest.matches("[0-9a-f]{64}")
                || generation < 1 || version < 1 || authVersion < 1
                || (state == State.ACTIVE ? topicMask < 1 || topicMask > 3 : topicMask != 0)
                || (state == State.GAPPING) != (gapReason != null)
                || gapReason == DeviceEventGapReasonEnum.DELETED) {
            throw new IllegalArgumentException("Invalid subscription lease");
        }
    }

    public String epoch() {
        return Long.toString(generation);
    }

    /** A Deleted control changes delivery generation, without fabricating a device-wide outage. */
    public SubscriptionPermit afterDeletion() {
        if (state != State.ACTIVE) {
            throw new IllegalStateException("Property deletion requires an active lease");
        }
        return new SubscriptionPermit(siteId, registrationId, deviceId, holderNodeId,
            Math.incrementExact(generation), Math.incrementExact(version), authVersion, expiresAt, state, topicMask,
            policyDigest, gapReason);
    }

    public boolean currentAt(Instant now) {
        return state != State.RELEASED && now.isBefore(expiresAt);
    }

    @Override
    public String toString() {
        return "SubscriptionPermit[state=" + state + ", generation=" + generation + ", version=" + version + "]";
    }
}
