package io.github.lunasaw.voglander.web.api.event.controller;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import io.github.lunasaw.voglander.client.domain.event.DeviceEventQueryDTO;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;

/**
 * Strict RFC 8259 flat JSON object parser for {@code POST /api/v1/events/page}.
 * Rejects empty bodies, duplicate keys (including escaped equivalents), trailing tokens,
 * trailing commas, unknown fields, explicit {@code null}, floats/exponents, wrong JSON types,
 * control characters, and out-of-range values without instantiating alternate JSON codecs (MODEL-01).
 */
final class DeviceEventPageBodyParser {

    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final int DEFAULT_PAGE = 1;
    private static final int MAX_PAGE = 100_000;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;
    private static final int MAX_ID_LENGTH = 64;
    private static final long MIN_WIRE_MILLIS = -62_135_596_800_000L;
    private static final long MAX_WIRE_MILLIS = 253_402_300_799_999L;

    private static final Set<String> ALLOWED_PROTOCOLS = Set.of("GB28181", "ONVIF");
    private static final Set<String> ALLOWED_MODES = Set.of("INSTANT", "DURATION");
    private static final Set<String> ALLOWED_STATUSES = Set.of("OCCURRED", "ACTIVE", "ENDED", "UNKNOWN");

    private final String text;
    private final int length;
    private int pos;

    private DeviceEventPageBodyParser(String text) {
        this.text = text;
        this.length = text.length();
        this.pos = 0;
    }

    static DeviceEventQueryDTO parse(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0 || rawBody.length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("request body must be a non-empty JSON object");
        }
        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(rawBody))
                .toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("request body must be valid UTF-8", ex);
        }
        return new DeviceEventPageBodyParser(decoded).parseObject();
    }

    private DeviceEventQueryDTO parseObject() {
        skipWhitespace();
        if (pos >= length || text.charAt(pos) != '{') {
            throw new IllegalArgumentException("request body must be a JSON object");
        }
        pos++;
        skipWhitespace();

        int page = DEFAULT_PAGE;
        int size = DEFAULT_SIZE;
        String deviceId = null;
        String channelId = null;
        String protocol = null;
        String eventType = null;
        String eventMode = null;
        String status = null;
        Long from = null;
        Long to = null;

        Set<String> seenKeys = new HashSet<>();
        if (pos < length && text.charAt(pos) == '}') {
            pos++;
        } else {
            while (true) {
                skipWhitespace();
                String key = parseString();
                if (!seenKeys.add(key)) {
                    throw new IllegalArgumentException("duplicate request field");
                }
                skipWhitespace();
                if (pos >= length || text.charAt(pos) != ':') {
                    throw new IllegalArgumentException("expected ':' after field name");
                }
                pos++;
                skipWhitespace();

                switch (key) {
                    case "page" -> page = parseIntRange(1, MAX_PAGE);
                    case "size" -> size = parseIntRange(1, MAX_SIZE);
                    case "deviceId" -> deviceId = parseIdentifier();
                    case "channelId" -> channelId = parseIdentifier();
                    case "protocol" -> protocol = parseEnum(ALLOWED_PROTOCOLS);
                    case "eventType" -> eventType = parseExactString(DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE);
                    case "eventMode" -> eventMode = parseEnum(ALLOWED_MODES);
                    case "status" -> status = parseEnum(ALLOWED_STATUSES);
                    case "from" -> from = parseWireMillis();
                    case "to" -> to = parseWireMillis();
                    default -> throw new IllegalArgumentException("unknown request field");
                }

                skipWhitespace();
                if (pos >= length) {
                    throw new IllegalArgumentException("unterminated JSON object");
                }
                char next = text.charAt(pos);
                if (next == '}') {
                    pos++;
                    break;
                }
                if (next == ',') {
                    pos++;
                    continue;
                }
                throw new IllegalArgumentException("expected ',' or '}' in JSON object");
            }
        }

        skipWhitespace();
        if (pos != length) {
            throw new IllegalArgumentException("trailing tokens after JSON object");
        }

        if (channelId != null && deviceId == null) {
            throw new IllegalArgumentException("channelId requires deviceId");
        }
        if (from != null && to != null && from >= to) {
            throw new IllegalArgumentException("from must be strictly less than to");
        }

        return new DeviceEventQueryDTO(
            null,
            deviceId,
            channelId,
            protocol,
            eventType,
            eventMode,
            status,
            from,
            to,
            page,
            size
        );
    }

    private int parseIntRange(int min, int max) {
        long value = parseStrictLong();
        if (value < min || value > max) {
            throw new IllegalArgumentException("integer field out of range");
        }
        return (int) value;
    }

    private long parseWireMillis() {
        long value = parseStrictLong();
        if (value < MIN_WIRE_MILLIS || value > MAX_WIRE_MILLIS) {
            throw new IllegalArgumentException("timestamp out of range");
        }
        return value;
    }

    private long parseStrictLong() {
        int start = pos;
        if (pos < length && text.charAt(pos) == '-') {
            pos++;
        }
        if (pos >= length) {
            throw new IllegalArgumentException("expected integer");
        }
        char first = text.charAt(pos);
        if (first == '0') {
            pos++;
        } else if (first >= '1' && first <= '9') {
            pos++;
            while (pos < length && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                pos++;
            }
        } else {
            throw new IllegalArgumentException("expected integer");
        }
        // Reject leading zeros, decimals (1.0), exponents (1e2), or attached garbage.
        if (pos < length && !isValueDelimiter(text.charAt(pos))) {
            throw new IllegalArgumentException("non-integer number token");
        }
        try {
            return Long.parseLong(text.substring(start, pos));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("integer overflow", ex);
        }
    }

    private String parseIdentifier() {
        String value = parseString();
        if (value.isEmpty() || value.isBlank() || value.length() > MAX_ID_LENGTH || containsControlChar(value)) {
            throw new IllegalArgumentException("invalid identifier");
        }
        return value;
    }

    private String parseEnum(Set<String> allowed) {
        String value = parseString();
        if (!allowed.contains(value)) {
            throw new IllegalArgumentException("invalid enum value");
        }
        return value;
    }

    private String parseExactString(String expected) {
        String value = parseString();
        if (!expected.equals(value)) {
            throw new IllegalArgumentException("invalid eventType");
        }
        return value;
    }

    private String parseString() {
        if (pos >= length || text.charAt(pos) != '"') {
            throw new IllegalArgumentException("expected JSON string");
        }
        pos++;
        StringBuilder out = new StringBuilder();
        while (pos < length) {
            char c = text.charAt(pos++);
            if (c == '"') {
                return out.toString();
            }
            if (c < 0x20) {
                throw new IllegalArgumentException("unescaped control character in JSON string");
            }
            if (c != '\\') {
                if (Character.isSurrogate(c)) {
                    if (!Character.isHighSurrogate(c) || pos >= length || !Character.isLowSurrogate(text.charAt(pos))) {
                        throw new IllegalArgumentException("invalid surrogate in JSON string");
                    }
                    out.append(c).append(text.charAt(pos++));
                } else {
                    out.append(c);
                }
                continue;
            }
            if (pos >= length) {
                throw new IllegalArgumentException("unterminated escape sequence");
            }
            char esc = text.charAt(pos++);
            switch (esc) {
                case '"' -> out.append('"');
                case '\\' -> out.append('\\');
                case '/' -> out.append('/');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'u' -> {
                    char decoded = parseHex4();
                    if (Character.isHighSurrogate(decoded)) {
                        if (pos + 6 > length || text.charAt(pos) != '\\' || text.charAt(pos + 1) != 'u') {
                            throw new IllegalArgumentException("unpaired high surrogate escape");
                        }
                        pos += 2;
                        char low = parseHex4();
                        if (!Character.isLowSurrogate(low)) {
                            throw new IllegalArgumentException("invalid low surrogate escape");
                        }
                        out.append(decoded).append(low);
                    } else if (Character.isLowSurrogate(decoded)) {
                        throw new IllegalArgumentException("unpaired low surrogate escape");
                    } else {
                        out.append(decoded);
                    }
                }
                default -> throw new IllegalArgumentException("invalid JSON escape sequence");
            }
        }
        throw new IllegalArgumentException("unterminated JSON string");
    }

    private char parseHex4() {
        if (pos + 4 > length) {
            throw new IllegalArgumentException("incomplete unicode escape");
        }
        int code = 0;
        for (int i = 0; i < 4; i++) {
            int digit = Character.digit(text.charAt(pos++), 16);
            if (digit < 0) {
                throw new IllegalArgumentException("invalid unicode escape hex digit");
            }
            code = (code << 4) | digit;
        }
        return (char) code;
    }

    private void skipWhitespace() {
        while (pos < length) {
            char c = text.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                pos++;
            } else {
                break;
            }
        }
    }

    private static boolean isValueDelimiter(char c) {
        return c == ',' || c == '}' || c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    private static boolean containsControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}
