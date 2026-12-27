package io.github.lunasaw.voglander.service.event;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for {@code tb_event_signal} detail retention (Contract §16, D09).
 * <p>
 * {@code signal-detail-retention-days} is intentionally bound as a raw {@link String} so invalid
 * values ({@code "0"}, {@code "-5"}, {@code "abc"}) are rejected at runtime with an explicit
 * configuration error rather than crashing startup or being interpreted as immediate purge.
 */
@Component
@ConfigurationProperties(prefix = "voglander.event")
public class DeviceEventRetentionProperties {

    public static final Duration DEFAULT_INTERVAL = Duration.ofMinutes(15);
    public static final int DEFAULT_BATCH_SIZE = 500;
    public static final Duration DEFAULT_MAX_DURATION = Duration.ofSeconds(30);

    public sealed interface RetentionDaysState
        permits RetentionDaysState.Unset, RetentionDaysState.Valid, RetentionDaysState.Invalid {

        record Unset() implements RetentionDaysState {}

        record Valid(int days) implements RetentionDaysState {}

        record Invalid(String rawValue) implements RetentionDaysState {}
    }

    /** Positive integer days (24h units); unset pauses cleanup; invalid values are rejected. */
    private String signalDetailRetentionDays;

    /** Check interval; defaults to 15m (PT15M); must be strictly positive. */
    private Duration signalDetailRetentionInterval = DEFAULT_INTERVAL;

    /** Candidate batch size per short transaction; defaults to 500; must be >= 1. */
    private int signalDetailRetentionBatchSize = DEFAULT_BATCH_SIZE;

    /** Maximum wall-clock duration per cleanup round; defaults to 30s (PT30S); must be strictly positive. */
    private Duration signalDetailRetentionMaxDuration = DEFAULT_MAX_DURATION;

    public String getSignalDetailRetentionDays() {
        return signalDetailRetentionDays;
    }

    public void setSignalDetailRetentionDays(String signalDetailRetentionDays) {
        this.signalDetailRetentionDays = signalDetailRetentionDays;
    }

    public Duration getSignalDetailRetentionInterval() {
        return signalDetailRetentionInterval;
    }

    public void setSignalDetailRetentionInterval(Duration signalDetailRetentionInterval) {
        this.signalDetailRetentionInterval = signalDetailRetentionInterval;
    }

    public int getSignalDetailRetentionBatchSize() {
        return signalDetailRetentionBatchSize;
    }

    public void setSignalDetailRetentionBatchSize(int signalDetailRetentionBatchSize) {
        this.signalDetailRetentionBatchSize = signalDetailRetentionBatchSize;
    }

    public Duration getSignalDetailRetentionMaxDuration() {
        return signalDetailRetentionMaxDuration;
    }

    public void setSignalDetailRetentionMaxDuration(Duration signalDetailRetentionMaxDuration) {
        this.signalDetailRetentionMaxDuration = signalDetailRetentionMaxDuration;
    }

    public RetentionDaysState retentionDaysState() {
        if (signalDetailRetentionDays == null || signalDetailRetentionDays.isEmpty()) {
            return new RetentionDaysState.Unset();
        }
        if (!signalDetailRetentionDays.matches("^[0-9]+$")) {
            return new RetentionDaysState.Invalid(signalDetailRetentionDays);
        }
        try {
            int days = Integer.parseInt(signalDetailRetentionDays);
            if (days <= 0) {
                return new RetentionDaysState.Invalid(signalDetailRetentionDays);
            }
            return new RetentionDaysState.Valid(days);
        } catch (NumberFormatException ex) {
            return new RetentionDaysState.Invalid(signalDetailRetentionDays);
        }
    }

    public boolean isIntervalValid() {
        return signalDetailRetentionInterval != null
            && !signalDetailRetentionInterval.isZero()
            && !signalDetailRetentionInterval.isNegative();
    }

    public boolean isBatchSizeValid() {
        return signalDetailRetentionBatchSize >= 1;
    }

    public boolean isMaxDurationValid() {
        return signalDetailRetentionMaxDuration != null
            && !signalDetailRetentionMaxDuration.isZero()
            && !signalDetailRetentionMaxDuration.isNegative();
    }
}
