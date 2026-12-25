package io.github.lunasaw.voglander.manager.event;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;

/**
 * Normative canonical UTF-8 binary framing, hashing, budget, sequence, and boolean codec
 * for Device Perception Events V1.0 (§02, §05, §14).
 * <p>
 * Framing grammar (UTF-8, no BOM, no delimiters):
 * <ul>
 *   <li>{@code null} -> {@code N}</li>
 *   <li>{@code boolean} -> encoded as string {@code "1"} or {@code "0"}</li>
 *   <li>{@code String} -> {@code S} + 8 uppercase hex UTF-8 byte length + raw UTF-8 bytes</li>
 *   <li>{@code List} -> {@code L} + 8 uppercase hex element count + encoded elements in order</li>
 * </ul>
 */
@Component
public class DeviceEventCanonicalCodec {

    public static final String ONVIF_TOPICS_NAMESPACE = "http://www.onvif.org/ver10/topics";
    public static final String ONVIF_TOPIC_CELL_MOTION = "RuleEngine/CellMotionDetector/Motion";
    public static final String ONVIF_TOPIC_VIDEO_SOURCE_MOTION = "VideoSource/MotionAlarm";
    public static final String ONVIF_PROP_IS_MOTION = "IsMotion";
    public static final String ONVIF_PROP_STATE = "State";

    public static final String ONVIF_OP_INITIALIZED = "Initialized";
    public static final String ONVIF_OP_CHANGED = "Changed";
    public static final String ONVIF_OP_DELETED = "Deleted";

    public static final String GB_TOPIC_LOCAL_PATH = "Notify.Alarm";
    public static final String GB_ORIGINAL_TYPE = "GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2";

    public static final int MAX_ONVIF_SOURCES = 64;
    public static final int MAX_ONVIF_KEYS = 64;
    public static final int MAX_ONVIF_ATTRIBUTES = 128;
    public static final int MAX_ONVIF_ITEM_LENGTH = 256;
    public static final int MAX_ONVIF_TOPIC_SEGMENTS = 8;
    public static final int MAX_ONVIF_TOPIC_LENGTH = 512;
    public static final int MAX_TEXT_LENGTH = 16_384;
    public static final int MAX_SEQUENCE_LENGTH = 64;

    private static final HexFormat LOWER_HEX = HexFormat.of();
    private static final Pattern LOWER_HEX_32 = Pattern.compile("^[0-9a-f]{32}$");
    private static final Pattern URL_SCHEME = Pattern.compile("(?i)[a-z][a-z0-9+.-]*://");
    private static final Pattern USERINFO_AT = Pattern.compile("(?i)[^\\s/@:]+:[^\\s/@]*@[^\\s/]+");
    private static final Pattern DRIVE_PATH = Pattern.compile("^[a-zA-Z]:\\\\");
    private static final Set<String> FORBIDDEN_CREDENTIAL_NAMES = Set.of(
        "password", "passwd", "pwd", "secret", "token", "access_token", "refresh_token",
        "auth_token", "authorization", "cookie", "credential", "credentials", "apikey",
        "api_key", "access_key", "secret_key", "private_key", "username", "user_name",
        "user", "bearer", "basic"
    );

    public record EncodedValue(String canonicalText, String sha256Hex) {}

    public static final class CodecValidationException extends RuntimeException {
        private final DeviceEventDiagnosticCode diagnosticCode;
        private final String safeReason;

        public CodecValidationException(DeviceEventDiagnosticCode diagnosticCode, String safeReason) {
            super(safeReason);
            this.diagnosticCode = diagnosticCode;
            this.safeReason = safeReason;
        }

        public DeviceEventDiagnosticCode diagnosticCode() {
            return diagnosticCode;
        }

        public String safeReason() {
            return safeReason;
        }
    }

    // -------------------------------------------------------------------------
    // Core canonical framing (N / S<8HEX> / L<8HEX>)
    // -------------------------------------------------------------------------

    public byte[] encodeValue(Object value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        writeValue(out, value);
        return out.toByteArray();
    }

    public String encodeValueAsString(Object value) {
        return new String(encodeValue(value), StandardCharsets.UTF_8);
    }

    public EncodedValue encodeAndHash(Object value) {
        byte[] bytes = encodeValue(value);
        String text = new String(bytes, StandardCharsets.UTF_8);
        return new EncodedValue(text, sha256Hex(bytes));
    }

    private void writeValue(ByteArrayOutputStream out, Object value) {
        if (value == null) {
            out.write('N');
            return;
        }
        if (value instanceof Boolean b) {
            writeString(out, b ? "1" : "0");
            return;
        }
        if (value instanceof String s) {
            writeString(out, s);
            return;
        }
        if (value instanceof List<?> list) {
            String header = String.format(Locale.ROOT, "L%08X", list.size());
            out.writeBytes(header.getBytes(StandardCharsets.US_ASCII));
            for (Object item : list) {
                writeValue(out, item);
            }
            return;
        }
        throw new IllegalArgumentException("Unsupported canonical value type: " + value.getClass().getName());
    }

    private void writeString(ByteArrayOutputStream out, String s) {
        byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
        String header = String.format(Locale.ROOT, "S%08X", utf8.length);
        out.writeBytes(header.getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(utf8);
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return LOWER_HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    // -------------------------------------------------------------------------
    // Validation helpers
    // -------------------------------------------------------------------------

    public boolean isValidId32(String value) {
        return value != null && LOWER_HEX_32.matcher(value).matches();
    }

    public void validateNoNul(String value, DeviceEventDiagnosticCode code, String fieldName) {
        if (value != null && value.indexOf('\0') >= 0) {
            throw new CodecValidationException(code, fieldName + " contains NUL character");
        }
    }

    public void validateIdentifier(String value, int maxLen, DeviceEventDiagnosticCode code, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new CodecValidationException(code, fieldName + " must not be blank");
        }
        validateNoNul(value, code, fieldName);
        if (value.codePointCount(0, value.length()) > maxLen || value.length() > maxLen) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE, fieldName + " exceeds max length");
        }
    }

    /**
     * Normalizes an unsigned decimal sequence string per §14 (strips leading zeros, zero -> "0").
     */
    public String normalizeSequence(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNORDERED_INPUT, "sequence is blank");
        }
        validateNoNul(raw, DeviceEventDiagnosticCode.UNORDERED_INPUT, "sequence");
        if (raw.length() > MAX_SEQUENCE_LENGTH) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE, "sequence exceeds 64 characters");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                throw new CodecValidationException(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "sequence must contain unsigned decimal digits only");
            }
        }
        int firstNonZero = 0;
        while (firstNonZero < raw.length() - 1 && raw.charAt(firstNonZero) == '0') {
            firstNonZero++;
        }
        return raw.substring(firstNonZero);
    }

    /**
     * Compares two already-normalized unsigned decimal sequences numerically without overflow.
     */
    public int compareCanonicalSequences(String a, String b) {
        if (a.length() != b.length()) {
            return Integer.compare(a.length(), b.length());
        }
        return a.compareTo(b);
    }

    /**
     * Validates and parses ONVIF PropertyOperation (case-sensitive: Initialized, Changed, Deleted).
     */
    public String validateOnvifPropertyOperation(String rawOperation) {
        if (rawOperation == null) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                "ONVIF PropertyOperation is missing");
        }
        validateNoNul(rawOperation, DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION, "propertyOperation");
        return switch (rawOperation) {
            case ONVIF_OP_INITIALIZED, ONVIF_OP_CHANGED, ONVIF_OP_DELETED -> rawOperation;
            default -> throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                "unsupported ONVIF PropertyOperation");
        };
    }

    /**
     * Normalizes an ONVIF boolean property value using XML Schema {@code whiteSpace=collapse} (§02):
     * folds {@code \t}, {@code \n}, {@code \r} to space, collapses consecutive spaces, trims leading/trailing
     * spaces, and accepts ONLY lowercase {@code true}, {@code false}, {@code 1}, {@code 0}.
     */
    public boolean parseOnvifBoolean(String rawValue) {
        if (rawValue == null) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_BOOLEAN,
                "ONVIF boolean value is null");
        }
        validateNoNul(rawValue, DeviceEventDiagnosticCode.INVALID_BOOLEAN, "booleanValue");
        String collapsed = xmlSchemaCollapse(rawValue);
        return switch (collapsed) {
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_BOOLEAN,
                "invalid ONVIF boolean lexical value");
        };
    }

    /**
     * Validates a lossless list of raw ONVIF property values for a single property name (§02).
     * {@code Deleted} forbids any value; {@code Initialized}/{@code Changed} require exactly one valid boolean.
     */
    public Boolean parseOnvifPropertyValues(String propertyOperation, List<String> rawValues) {
        String op = validateOnvifPropertyOperation(propertyOperation);
        int count = rawValues == null ? 0 : rawValues.size();
        if (ONVIF_OP_DELETED.equals(op)) {
            if (count > 0) {
                throw new CodecValidationException(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY,
                    "ONVIF Deleted operation must not carry boolean or duplicate property values");
            }
            return null;
        }
        if (count == 0) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_BOOLEAN,
                "ONVIF property value is missing");
        }
        if (count > 1) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY,
                "ONVIF property contains multiple values");
        }
        return parseOnvifBoolean(rawValues.get(0));
    }

    public static String xmlSchemaCollapse(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        boolean inWhitespace = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                if (!inWhitespace) {
                    sb.append(' ');
                    inWhitespace = true;
                }
            } else {
                sb.append(c);
                inWhitespace = false;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ' ') {
            sb.setLength(len - 1);
        }
        return sb.toString();
    }

    /**
     * Validates ONVIF namespace URI, topic local path, topic budget (<= 8 segments, <= 512 chars),
     * and exact allowed property name for V1 {@code motion.detected}.
     */
    public String validateOnvifTopicAndProperty(String namespaceUri, String localPath, String propertyName) {
        if (namespaceUri == null || namespaceUri.isBlank()) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_NAMESPACE,
                "ONVIF topic namespace URI is missing");
        }
        validateNoNul(namespaceUri, DeviceEventDiagnosticCode.UNKNOWN_NAMESPACE, "topicNamespaceUri");
        if (!ONVIF_TOPICS_NAMESPACE.equals(namespaceUri)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_NAMESPACE,
                "unsupported ONVIF topic namespace URI");
        }
        if (localPath == null || localPath.isBlank()) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
                "ONVIF topic local path is missing");
        }
        validateNoNul(localPath, DeviceEventDiagnosticCode.UNKNOWN_TOPIC, "topicLocalPath");
        String fullTopic = namespaceUri + "/" + localPath;
        if (fullTopic.codePointCount(0, fullTopic.length()) > MAX_ONVIF_TOPIC_LENGTH) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE,
                "ONVIF full topic exceeds 512 characters");
        }
        String[] segments = localPath.split("/", -1);
        if (segments.length > MAX_ONVIF_TOPIC_SEGMENTS) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE,
                "ONVIF topic exceeds 8 segments");
        }
        for (String seg : segments) {
            if (seg.isBlank()) {
                throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
                    "ONVIF topic contains empty segment");
            }
        }
        if (ONVIF_TOPIC_CELL_MOTION.equals(localPath)) {
            if (!ONVIF_PROP_IS_MOTION.equals(propertyName)) {
                throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
                    "CellMotionDetector topic requires IsMotion property");
            }
        } else if (ONVIF_TOPIC_VIDEO_SOURCE_MOTION.equals(localPath)) {
            if (!ONVIF_PROP_STATE.equals(propertyName)) {
                throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
                    "VideoSource/MotionAlarm topic requires State property");
            }
        } else {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
                "unsupported ONVIF motion topic");
        }
        return "ONVIF/" + namespaceUri + "/" + localPath;
    }

    // -------------------------------------------------------------------------
    // Tagged canonical encodings (§14)
    // -------------------------------------------------------------------------

    /**
     * Encodes {@code src1} source identity and computes its 64-char SHA-256 {@code source_fingerprint}.
     */
    public EncodedValue encodeSrc1(String siteId,
                                   DeviceEventProtocolEnum protocol,
                                   String registrationId,
                                   String deviceId,
                                   String channelRegistrationId,
                                   String channelId,
                                   String eventType,
                                   String topicNamespaceUri,
                                   String topicLocalPath,
                                   List<NameValuePair> stableSources,
                                   List<NameValuePair> stableKeys,
                                   String propertyName) {
        if (protocol == null) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT, "protocol is missing");
        }
        validateIdentifier(siteId, 128, DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE, "siteId");
        validateIdentifier(registrationId, 128, DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE, "registrationId");
        validateIdentifier(deviceId, 64, DeviceEventDiagnosticCode.SOURCE_DRIFT, "deviceId");
        if ((channelId == null) != (channelRegistrationId == null)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                "channelId and channelRegistrationId must be paired");
        }
        if (channelId != null) {
            validateIdentifier(channelId, 64, DeviceEventDiagnosticCode.SOURCE_DRIFT, "channelId");
            validateIdentifier(channelRegistrationId, 128,
                DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE, "channelRegistrationId");
        }
        if (!"motion.detected".equals(eventType)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_TOPIC, "unsupported eventType");
        }

        String canonicalNs;
        String canonicalLocalPath;
        List<List<String>> encodedSources;
        List<List<String>> encodedKeys;
        String canonicalProp;

        if (protocol == DeviceEventProtocolEnum.GB28181) {
            canonicalNs = null;
            canonicalLocalPath = GB_TOPIC_LOCAL_PATH;
            encodedSources = List.of();
            encodedKeys = List.of();
            canonicalProp = null;
        } else {
            validateOnvifTopicAndProperty(topicNamespaceUri, topicLocalPath, propertyName);
            canonicalNs = topicNamespaceUri;
            canonicalLocalPath = topicLocalPath;
            encodedSources = validateAndSortOnvifIdentityPairs(stableSources, MAX_ONVIF_SOURCES, "Source");
            encodedKeys = validateAndSortOnvifIdentityPairs(stableKeys, MAX_ONVIF_KEYS, "Key");
            canonicalProp = propertyName;
        }

        List<Object> payload = new ArrayList<>(13);
        payload.add("src1");
        payload.add(siteId);
        payload.add(protocol.name());
        payload.add(registrationId);
        payload.add(deviceId);
        payload.add(channelRegistrationId);
        payload.add(channelId);
        payload.add(eventType);
        payload.add(canonicalNs);
        payload.add(canonicalLocalPath);
        payload.add(encodedSources);
        payload.add(encodedKeys);
        payload.add(canonicalProp);

        EncodedValue encoded = encodeAndHash(payload);
        if (encoded.canonicalText().length() > MAX_TEXT_LENGTH) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE,
                "source_identity exceeds 16384 characters");
        }
        return encoded;
    }

    /**
     * Encodes ONVIF public {@code skey1} and returns its 64-char SHA-256 {@code source_key}.
     * Locked #527 vector:
     * {@code ONVIF + http://www.onvif.org/ver10/topics + RuleEngine/CellMotionDetector/Motion
     *   + Source=[["Rule","MyMotionDetectorRule"],["VideoSourceConfigurationToken","VSC_1"]]
     *   + Key=[] + propertyName="IsMotion"}
     * -> {@code 3f497f295c1720f7ef33210db5bba8fd8ce1a124ac287a7c04f2c92051ffbb39}.
     */
    public EncodedValue encodeSkey1(String topicNamespaceUri,
                                    String topicLocalPath,
                                    List<NameValuePair> stableSources,
                                    List<NameValuePair> stableKeys,
                                    String propertyName) {
        validateOnvifTopicAndProperty(topicNamespaceUri, topicLocalPath, propertyName);
        List<List<String>> encodedSources = validateAndSortOnvifIdentityPairs(stableSources, MAX_ONVIF_SOURCES, "Source");
        List<List<String>> encodedKeys = validateAndSortOnvifIdentityPairs(stableKeys, MAX_ONVIF_KEYS, "Key");

        List<Object> payload = List.of(
            "skey1",
            DeviceEventProtocolEnum.ONVIF.name(),
            topicNamespaceUri,
            topicLocalPath,
            encodedSources,
            encodedKeys,
            propertyName
        );
        return encodeAndHash(payload);
    }

    /**
     * Encodes {@code id1} dedup key from verified notification scope and stable source notification ID.
     */
    public EncodedValue encodeId1(String notificationScope, String sourceNotificationId) {
        validateIdentifier(notificationScope, 128, DeviceEventDiagnosticCode.SOURCE_DRIFT, "sourceNotificationScope");
        validateIdentifier(sourceNotificationId, 256, DeviceEventDiagnosticCode.SOURCE_DRIFT, "sourceNotificationId");
        return encodeAndHash(List.of("id1", notificationScope, sourceNotificationId));
    }

    /**
     * Encodes {@code gb1} dedup key: packet DeviceID, canonical SN, method "5", nested type "2", canonical trusted AlarmTime.
     */
    public EncodedValue encodeGb1(String packetDeviceId,
                                  String rawSn,
                                  String alarmMethod,
                                  String alarmType,
                                  String canonicalOccurredAtUtc30) {
        validateIdentifier(packetDeviceId, 64, DeviceEventDiagnosticCode.SOURCE_DRIFT, "gbPacketDeviceId");
        String canonicalSn = normalizeSequence(rawSn);
        if (!"5".equals(alarmMethod) || !"2".equals(alarmType)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
                "GB28181 V1 requires AlarmMethod=5 and Info.AlarmType=2");
        }
        if (canonicalOccurredAtUtc30 == null || canonicalOccurredAtUtc30.length() != 30) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME,
                "GB28181 gb1 dedup strategy requires a trusted AlarmTime");
        }
        return encodeAndHash(List.of("gb1", packetDeviceId, canonicalSn, "5", "2", canonicalOccurredAtUtc30));
    }

    /**
     * Encodes {@code on1-seq} dedup key: PropertyOperation, canonical boolean ("1"/"0"), sequenceScope, canonical sequence.
     */
    public EncodedValue encodeOn1Seq(String propertyOperation,
                                     boolean active,
                                     String sequenceScope,
                                     String rawSequence) {
        String op = validateOnvifPropertyOperation(propertyOperation);
        if (ONVIF_OP_DELETED.equals(op)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                "Deleted does not produce on1-seq dedup key");
        }
        validateIdentifier(sequenceScope, 128, DeviceEventDiagnosticCode.UNORDERED_INPUT, "sequenceScope");
        String canonicalSeq = normalizeSequence(rawSequence);
        return encodeAndHash(List.of("on1-seq", op, active, sequenceScope, canonicalSeq));
    }

    /**
     * Encodes {@code on1-time} dedup key: PropertyOperation, canonical boolean ("1"/"0"), canonical trusted source time.
     */
    public EncodedValue encodeOn1Time(String propertyOperation,
                                      boolean active,
                                      String canonicalOccurredAtUtc30) {
        String op = validateOnvifPropertyOperation(propertyOperation);
        if (ONVIF_OP_DELETED.equals(op)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                "Deleted does not produce on1-time dedup key");
        }
        if (canonicalOccurredAtUtc30 == null || canonicalOccurredAtUtc30.length() != 30) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME,
                "ONVIF on1-time dedup strategy requires a trusted source timestamp");
        }
        return encodeAndHash(List.of("on1-time", op, active, canonicalOccurredAtUtc30));
    }

    /**
     * Encodes {@code move1} same-motion correlation key.
     */
    public EncodedValue encodeMove1(String correlationScope, String sourceEventId) {
        validateIdentifier(correlationScope, 128, DeviceEventDiagnosticCode.SOURCE_DRIFT, "correlationScope");
        validateIdentifier(sourceEventId, 256, DeviceEventDiagnosticCode.SOURCE_DRIFT, "sourceEventId");
        return encodeAndHash(List.of("move1", correlationScope, sourceEventId));
    }

    /**
     * Encodes {@code attr1} diagnostic attributes sorted by UTF-8 bytes of (name, value), preserving duplicates.
     */
    public String encodeAttr1(List<NameValuePair> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return null;
        }
        if (attributes.size() > MAX_ONVIF_ATTRIBUTES) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE,
                "diagnostic attributes exceed 128 items");
        }
        List<List<String>> pairs = new ArrayList<>(attributes.size());
        for (NameValuePair pair : attributes) {
            if (pair == null) {
                throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                    "diagnostic attribute entry is null");
            }
            validatePairName(pair.name(), "attribute.name");
            if (pair.value() != null) {
                validateDiagnosticValue(pair.value(), "attribute.value");
            }
            List<String> tuple = new ArrayList<>(2);
            tuple.add(pair.name());
            tuple.add(pair.value());
            pairs.add(tuple);
        }
        sortPairsByUtf8Bytes(pairs);
        String encoded = encodeValueAsString(List.of("attr1", pairs));
        if (encoded.length() > MAX_TEXT_LENGTH) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE,
                "attributes_text exceeds 16384 characters");
        }
        return encoded;
    }

    // -------------------------------------------------------------------------
    // Pair validation, credential/URL/raw-path rejection, and UTF-8 sorting
    // -------------------------------------------------------------------------

    private List<List<String>> validateAndSortOnvifIdentityPairs(List<NameValuePair> rawPairs,
                                                                 int maxItems,
                                                                 String label) {
        if (rawPairs == null || rawPairs.isEmpty()) {
            return List.of();
        }
        if (rawPairs.size() > maxItems) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE,
                "ONVIF " + label + " exceeds " + maxItems + " items");
        }
        List<List<String>> sorted = new ArrayList<>(rawPairs.size());
        for (NameValuePair pair : rawPairs) {
            if (pair == null) {
                throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                    "ONVIF " + label + " entry is null");
            }
            validatePairName(pair.name(), label + ".name");
            validateIdentityValue(pair.value(), label + ".value");
            List<String> tuple = new ArrayList<>(2);
            tuple.add(pair.name());
            tuple.add(pair.value());
            sorted.add(tuple);
        }
        sortPairsByUtf8Bytes(sorted);
        return sorted;
    }

    private void validatePairName(String name, String field) {
        if (name == null || name.isBlank()) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT, field + " must not be blank");
        }
        validateNoNul(name, DeviceEventDiagnosticCode.SOURCE_DRIFT, field);
        if (name.codePointCount(0, name.length()) > MAX_ONVIF_ITEM_LENGTH) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE, field + " exceeds 256 characters");
        }
        String normalized = name.trim().toLowerCase(Locale.ROOT);
        if (FORBIDDEN_CREDENTIAL_NAMES.contains(normalized)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                field + " contains forbidden credential key");
        }
        if (containsRawXmlOrCredentials(name)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                field + " contains forbidden URL, XML, or credential content");
        }
    }

    private void validateIdentityValue(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT, field + " must not be blank");
        }
        validateNoNul(value, DeviceEventDiagnosticCode.SOURCE_DRIFT, field);
        if (value.codePointCount(0, value.length()) > MAX_ONVIF_ITEM_LENGTH) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE, field + " exceeds 256 characters");
        }
        if (containsRawXmlOrCredentials(value) || isRawFilePath(value)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                field + " contains forbidden URL, path, XML, or credential content");
        }
    }

    private void validateDiagnosticValue(String value, String field) {
        validateNoNul(value, DeviceEventDiagnosticCode.SOURCE_DRIFT, field);
        if (value.codePointCount(0, value.length()) > MAX_ONVIF_ITEM_LENGTH) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE, field + " exceeds 256 characters");
        }
        if (containsRawXmlOrCredentials(value)) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                field + " contains forbidden URL, XML, or credential content");
        }
    }

    private static boolean containsRawXmlOrCredentials(String value) {
        if (URL_SCHEME.matcher(value).find() || USERINFO_AT.matcher(value).find()) {
            return true;
        }
        if (value.indexOf('<') >= 0 || value.indexOf('>') >= 0) {
            return true;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.startsWith("bearer ") || lower.startsWith("basic ");
    }

    private static boolean isRawFilePath(String value) {
        return value.startsWith("/") || value.startsWith("\\") || DRIVE_PATH.matcher(value).find();
    }

    private static void sortPairsByUtf8Bytes(List<List<String>> pairs) {
        pairs.sort((a, b) -> {
            int cmp = compareUtf8Nullable(a.get(0), b.get(0));
            if (cmp != 0) {
                return cmp;
            }
            return compareUtf8Nullable(a.get(1), b.get(1));
        });
    }

    private static int compareUtf8Nullable(String a, String b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        return Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
