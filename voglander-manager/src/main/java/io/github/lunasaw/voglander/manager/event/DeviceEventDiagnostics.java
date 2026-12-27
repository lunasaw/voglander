package io.github.lunasaw.voglander.manager.event;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.LongAdder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;

/**
 * Sanitized structured logger and diagnostic counter registry for Device Perception Events V1.0 (§14).
 * <p>
 * Never logs raw XML, credentials, URL userinfo, or unhashed site/registration identifiers.
 */
@Component
public class DeviceEventDiagnostics {

    private static final Logger log = LoggerFactory.getLogger(DeviceEventDiagnostics.class);
    private static final HexFormat LOWER_HEX = HexFormat.of();
    private static final int MAX_REASON_CODEPOINTS = 256;
    private static final int MAX_RECENT_RECORDS = 128;

    public record DiagnosticRecord(
        DeviceEventDiagnosticCode diagnosticCode,
        String siteIdDigest,
        String registrationIdDigest,
        String protocol,
        Long receivedTime,
        String dedupKey,
        String sourceSequence,
        String sequenceScope,
        String reason
    ) {}

    private final ConcurrentHashMap<DeviceEventDiagnosticCode, LongAdder> counters = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<DiagnosticRecord> recent = new ConcurrentLinkedDeque<>();

    public DiagnosticRecord record(DeviceEventDiagnosticCode code,
                                   String siteId,
                                   String registrationId,
                                   DeviceEventProtocolEnum protocol,
                                   Long receivedTimeMs,
                                   String dedupKey,
                                   String sourceSequence,
                                   String sequenceScope,
                                   String reason) {
        Objects.requireNonNull(code, "diagnosticCode must not be null");
        String siteDigest = digestIfPresent(siteId);
        String regDigest = digestIfPresent(registrationId);
        String proto = protocol == null ? null : protocol.name();
        String safeDedup = isSafeHex64(dedupKey) ? dedupKey : null;
        String safeSeq = isSafeToken(sourceSequence, 64) ? sourceSequence : null;
        String safeScope = isSafeToken(sequenceScope, 128) ? sequenceScope : null;
        String safeReason = sanitizeReason(reason);

        DiagnosticRecord rec = new DiagnosticRecord(
            code, siteDigest, regDigest, proto, receivedTimeMs, safeDedup, safeSeq, safeScope, safeReason);

        counters.computeIfAbsent(code, ignored -> new LongAdder()).increment();
        recent.addLast(rec);
        while (recent.size() > MAX_RECENT_RECORDS) {
            recent.pollFirst();
        }

        log.warn("device_event_diagnostic diagnosticCode={} siteIdDigest={} registrationIdDigest={} protocol={} "
                + "receivedTime={} dedupKey={} sourceSequence={} sequenceScope={} reason={}",
            rec.diagnosticCode(), rec.siteIdDigest(), rec.registrationIdDigest(), rec.protocol(),
            rec.receivedTime(), rec.dedupKey(), rec.sourceSequence(), rec.sequenceScope(), rec.reason());
        return rec;
    }

    public long count(DeviceEventDiagnosticCode code) {
        LongAdder adder = counters.get(code);
        return adder == null ? 0L : adder.sum();
    }

    public Map<DeviceEventDiagnosticCode, Long> snapshotCounts() {
        EnumMap<DeviceEventDiagnosticCode, Long> map = new EnumMap<>(DeviceEventDiagnosticCode.class);
        for (DeviceEventDiagnosticCode code : DeviceEventDiagnosticCode.values()) {
            long c = count(code);
            if (c > 0) {
                map.put(code, c);
            }
        }
        return map;
    }

    public List<DiagnosticRecord> recentRecords() {
        return List.copyOf(recent);
    }

    public void resetForTest() {
        counters.clear();
        recent.clear();
    }

    public static String sha256RawUtf8(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return LOWER_HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String digestIfPresent(String value) {
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
            return null;
        }
        return sha256RawUtf8(value);
    }

    private static boolean isSafeHex64(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeToken(String value, int maxLen) {
        if (value == null || value.isBlank() || value.length() > maxLen) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return !value.contains("://") && !value.contains("@");
    }

    private static String sanitizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "unspecified";
        }
        StringBuilder sb = new StringBuilder();
        int codePoints = 0;
        for (int i = 0; i < reason.length() && codePoints < MAX_REASON_CODEPOINTS; ) {
            int cp = reason.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0 || Character.isISOControl(cp)) {
                sb.append(' ');
            } else {
                sb.appendCodePoint(cp);
            }
            codePoints++;
        }
        String sanitized = sb.toString().trim();
        if (sanitized.contains("://") || sanitized.contains("<") || sanitized.contains(">")) {
            return "sanitized_diagnostic_reason";
        }
        return sanitized.isEmpty() ? "unspecified" : sanitized;
    }
}
