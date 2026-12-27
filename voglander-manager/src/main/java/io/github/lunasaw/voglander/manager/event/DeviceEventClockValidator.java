package io.github.lunasaw.voglander.manager.event;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventModeEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventStatusEnum;

/**
 * Strict UTC nanosecond timestamp validator, offset-less local time converter using frozen device {@link ZoneId},
 * ±24h drift validator, and exact wire millisecond / {@code durationMs} calculator (§03, §14, D06, D10, D13).
 */
@Component
public class DeviceEventClockValidator {

    public static final Duration MAX_DRIFT = Duration.ofHours(24);
    public static final long MIN_WIRE_MILLIS = -62_135_596_800_000L; // 0001-01-01T00:00:00.000Z
    public static final long MAX_WIRE_MILLIS = 253_402_300_799_999L; // 9999-12-31T23:59:59.999Z

    private static final Pattern STRICT_UTC_30 = Pattern.compile(
        "^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})\\.([0-9]{9})Z$");

    private static final Pattern ISO_WITH_OFFSET = Pattern.compile(
        "^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.([0-9]{1,9}))?(Z|[+-][0-9]{2}:[0-9]{2}(?::[0-9]{2})?)$");

    private static final Pattern ISO_LOCAL = Pattern.compile(
        "^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.([0-9]{1,9}))?$");

    private static final DateTimeFormatter STRICT_UTC_FORMATTER =
        DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.nnnnnnnnn'Z'", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)
            .withZone(ZoneOffset.UTC);

    public enum Status {
        ABSENT,
        VALID,
        UNTRUSTED
    }

    public record ClockValidationResult(Status status, String utc30, Instant instant, String reason) {
        public static ClockValidationResult absent() {
            return new ClockValidationResult(Status.ABSENT, null, null, null);
        }

        public static ClockValidationResult valid(String utc30, Instant instant) {
            return new ClockValidationResult(Status.VALID, utc30, instant, null);
        }

        public static ClockValidationResult untrusted(String reason) {
            return new ClockValidationResult(Status.UNTRUSTED, null, null, reason);
        }

        public boolean isValid() {
            return status == Status.VALID;
        }

        public boolean isUntrusted() {
            return status == Status.UNTRUSTED;
        }
    }

    public String formatUtc30(Instant instant) {
        if (instant == null) {
            throw new IllegalArgumentException("instant must not be null");
        }
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        int year = utc.getYear();
        if (year < 1 || year > 9999) {
            throw new IllegalArgumentException("UTC year out of 0001..9999 range: " + year);
        }
        String formatted = STRICT_UTC_FORMATTER.format(utc);
        if (formatted.length() != 30) {
            throw new IllegalStateException("Unexpected UTC timestamp length: " + formatted.length());
        }
        return formatted;
    }

    /**
     * Parses a strict 30-character UTC storage timestamp ({@code YYYY-MM-DDTHH:mm:ss.fffffffffZ}, year 0001..9999).
     */
    public Instant parseStrictUtc30(String utc30) {
        if (utc30 == null || utc30.length() != 30 || utc30.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Timestamp must be a strict 30-char UTC nanosecond string");
        }
        Matcher m = STRICT_UTC_30.matcher(utc30);
        if (!m.matches()) {
            throw new IllegalArgumentException("Timestamp does not match YYYY-MM-DDTHH:mm:ss.fffffffffZ");
        }
        int year = Integer.parseInt(m.group(1));
        if (year < 1 || year > 9999) {
            throw new IllegalArgumentException("Year out of 0001..9999 range");
        }
        int month = Integer.parseInt(m.group(2));
        int day = Integer.parseInt(m.group(3));
        int hour = Integer.parseInt(m.group(4));
        int minute = Integer.parseInt(m.group(5));
        int second = Integer.parseInt(m.group(6));
        int nanos = Integer.parseInt(m.group(7));
        if (second > 59) {
            throw new IllegalArgumentException("Leap seconds are not allowed");
        }
        LocalDate date = LocalDate.of(year, month, day);
        LocalTime time = LocalTime.of(hour, minute, second, nanos);
        return LocalDateTime.of(date, time).toInstant(ZoneOffset.UTC);
    }

    /**
     * Validates and normalizes a raw device timestamp against {@code receivedAt} (±24h drift) and the device's
     * frozen {@link ZoneId} (only used for offset-less local timestamps; never falls back to server timezone).
     */
    public ClockValidationResult validateDeviceTime(String rawOccurredAt,
                                                    Instant receivedAt,
                                                    ZoneId frozenDeviceZone) {
        if (rawOccurredAt == null) {
            return ClockValidationResult.absent();
        }
        if (rawOccurredAt.isBlank()) {
            return ClockValidationResult.untrusted("device timestamp is blank");
        }
        if (rawOccurredAt.indexOf('\0') >= 0) {
            return ClockValidationResult.untrusted("device timestamp contains NUL");
        }
        if (!rawOccurredAt.equals(rawOccurredAt.trim())) {
            return ClockValidationResult.untrusted("device timestamp contains leading or trailing whitespace");
        }

        Instant parsed;
        Matcher withOffset = ISO_WITH_OFFSET.matcher(rawOccurredAt);
        if (withOffset.matches()) {
            try {
                parsed = parseOffsetDateTimeStrict(withOffset);
            } catch (RuntimeException ex) {
                return ClockValidationResult.untrusted("invalid calendar or offset in device timestamp");
            }
        } else {
            Matcher localMatcher = ISO_LOCAL.matcher(rawOccurredAt);
            if (!localMatcher.matches()) {
                return ClockValidationResult.untrusted("malformed device timestamp or >9 fractional digits");
            }
            if (frozenDeviceZone == null) {
                return ClockValidationResult.untrusted("offset-less device timestamp without frozen device timezone");
            }
            LocalDateTime ldt;
            try {
                ldt = parseLocalDateTimeStrict(localMatcher);
            } catch (RuntimeException ex) {
                return ClockValidationResult.untrusted("invalid calendar in offset-less device timestamp");
            }
            List<ZoneOffset> validOffsets = frozenDeviceZone.getRules().getValidOffsets(ldt);
            if (validOffsets.isEmpty()) {
                return ClockValidationResult.untrusted("offset-less device timestamp falls in DST gap");
            }
            if (validOffsets.size() > 1) {
                return ClockValidationResult.untrusted("offset-less device timestamp is ambiguous during DST overlap");
            }
            parsed = ldt.toInstant(validOffsets.get(0));
        }

        ZonedDateTime utc = parsed.atZone(ZoneOffset.UTC);
        if (utc.getYear() < 1 || utc.getYear() > 9999) {
            return ClockValidationResult.untrusted("normalized UTC year out of 0001..9999 range");
        }
        if (receivedAt != null && Duration.between(receivedAt, parsed).abs().compareTo(MAX_DRIFT) > 0) {
            return ClockValidationResult.untrusted("device timestamp exceeds +-24h drift from receivedAt");
        }
        return ClockValidationResult.valid(formatUtc30(parsed), parsed);
    }

    /**
     * Converts a strict 30-char UTC nanosecond string to truncated 64-bit Unix milliseconds for wire output (§03, D13).
     * Never write the truncated value back to storage.
     */
    public long toUnixMillisTruncated(String utc30) {
        Instant instant = parseStrictUtc30(utc30);
        // Floor-truncate nanoseconds to milliseconds (handles negative pre-1970 epochs cleanly).
        return Math.multiplyExact(instant.getEpochSecond(), 1000L) + (instant.getNano() / 1_000_000L);
    }

    /**
     * Computes exact wire {@code durationMs = endedTime - occurredTime} for ended {@code DURATION} events (§03, D13),
     * guaranteeing {@code occurredTime + durationMs == endedTime}. Returns {@code null} otherwise.
     */
    public Long computeDurationMs(DeviceEventModeEnum mode,
                                  DeviceEventStatusEnum status,
                                  Long occurredTimeMs,
                                  Long endedTimeMs) {
        if (mode != DeviceEventModeEnum.DURATION || status != DeviceEventStatusEnum.ENDED) {
            return null;
        }
        if (occurredTimeMs == null || endedTimeMs == null || endedTimeMs < occurredTimeMs) {
            return null;
        }
        return endedTimeMs - occurredTimeMs;
    }

    private static Instant parseOffsetDateTimeStrict(Matcher m) {
        LocalDateTime ldt = parseLocalDateTimeStrict(m);
        String offsetText = m.group(8);
        ZoneOffset offset = ZoneOffset.of(offsetText);
        return OffsetDateTime.of(ldt, offset).toInstant();
    }

    private static LocalDateTime parseLocalDateTimeStrict(Matcher m) {
        int year = Integer.parseInt(m.group(1));
        if (year < 1 || year > 9999) {
            throw new DateTimeParseException("Year out of range", m.group(0), 0);
        }
        int month = Integer.parseInt(m.group(2));
        int day = Integer.parseInt(m.group(3));
        int hour = Integer.parseInt(m.group(4));
        int minute = Integer.parseInt(m.group(5));
        int second = Integer.parseInt(m.group(6));
        if (second > 59) {
            throw new DateTimeParseException("Leap seconds rejected", m.group(0), 17);
        }
        String frac = m.group(7);
        int nanos = 0;
        if (frac != null) {
            String padded = frac + "000000000".substring(frac.length());
            nanos = Integer.parseInt(padded);
        }
        return LocalDateTime.of(LocalDate.of(year, month, day), LocalTime.of(hour, minute, second, nanos));
    }
}
