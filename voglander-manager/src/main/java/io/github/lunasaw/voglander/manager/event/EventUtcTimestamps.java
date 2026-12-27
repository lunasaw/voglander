package io.github.lunasaw.voglander.manager.event;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Shared fixed-width UTC nanosecond formatting, 32-char hex ID generation, and collision-free SHA-256 helpers.
 */
final class EventUtcTimestamps {

    private static final DateTimeFormatter UTC_NANOS =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.nnnnnnnnn'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final Pattern HEX_32 = Pattern.compile("^[0-9a-f]{32}$");
    private static final HexFormat LOWER_HEX = HexFormat.of();

    private EventUtcTimestamps() {}

    static String format(Instant instant) {
        if (instant == null) {
            throw new IllegalArgumentException("instant must not be null");
        }
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        int year = utc.getYear();
        if (year < 1 || year > 9999) {
            throw new IllegalArgumentException("instant year out of 0001..9999 range: " + year);
        }
        String formatted = UTC_NANOS.format(utc);
        if (formatted.length() != 30) {
            throw new IllegalStateException("Unexpected UTC timestamp length: " + formatted.length());
        }
        return formatted;
    }

    static String newId32() {
        return UUID.randomUUID().toString().replace("-", "").toLowerCase(Locale.ROOT);
    }

    static boolean isValidId32(String value) {
        return value != null && HEX_32.matcher(value).matches();
    }

    static String sha256Hex(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                if (part == null) {
                    digest.update((byte) 'N');
                } else {
                    byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                    String prefix = String.format(Locale.ROOT, "S%08X", bytes.length);
                    digest.update(prefix.getBytes(StandardCharsets.US_ASCII));
                    digest.update(bytes);
                }
            }
            return LOWER_HEX.formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
