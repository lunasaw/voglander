package io.github.lunasaw.voglander.service.vision.plugin.events;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.github.lunasaw.voglander.manager.manager.vision.VisionPluginEventManager;

import javax.sql.DataSource;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Platform-internal kernel; neither a Spring endpoint nor an authorization boundary. */
public final class VisionPluginEventCore {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern DETECTOR = Pattern.compile("[a-z][a-z0-9-]*(?:\\.[a-z][a-z0-9-]*)*");
    private static final Pattern TIME = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?Z");
    private static final int MAX_PAYLOAD = 65_536;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(20).maxNumberLength(48).build())
        .build()).enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                  .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final VisionPluginEventManager events;
    private final DataSource source;
    private final Clock clock;

    public VisionPluginEventCore(DataSource source, Clock clock) {
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
        this.events = new VisionPluginEventManager(source);
    }

    /** Constructed by the authorized scheduler/lease verifier; never deserialize this from an event. */
    public record Binding(String site, String task, String execution, String detector, long attempt) {
        public Binding {
            if (!id(site) || !id(task) || !id(execution) || !detectorName(detector) || attempt < 1)
                throw new IllegalArgumentException("Invalid trusted event scope");
        }
    }

    public record Receipt(long cursor, String eventId, String payloadSha256, long acceptedAtMs) {}
    public record OutboxRow(long cursor, String task, String execution, String detector, String eventId) {}

    public static final class Rejected extends RuntimeException {
        private final String code;
        private final int status;
        private Rejected(String code, int status) { super(code); this.code = code; this.status = status; }
        public String code() { return code; }
        public int status() { return status; }
    }

    /** Trusted coordinator only. Generation increases; stop is terminal for an execution ID. */
    public void open(Binding binding, long leaseUntilMs) throws SQLException {
        try {
            events.open(scope(binding), leaseUntilMs, clock);
        } catch (VisionPluginEventManager.Rejection failure) {
            throw rejected(failure);
        }
    }

    /** Terminal stop is fenced by current generation; no further events even if retries replay an ID. */
    public void stop(Binding binding) throws SQLException {
        try {
            events.stop(scope(binding));
        } catch (VisionPluginEventManager.Rejection failure) {
            throw rejected(failure);
        }
    }

    public Receipt append(Binding binding, byte[] envelope) throws SQLException {
        var event = parse(binding, envelope);
        try {
            return receipt(events.append(scope(binding), event.acceptedEvent(), clock));
        } catch (VisionPluginEventManager.Rejection failure) {
            throw rejected(failure);
        }
    }

    /** Internal site-scoped polling. A consumer still needs authorization before exposing rows. */
    public List<OutboxRow> readOutbox(String authorizedSite, long after, int limit) throws SQLException {
        if (!id(authorizedSite) || after < 0 || limit < 1 || limit > 250) throw new IllegalArgumentException("Invalid outbox window");
        return events.outbox(authorizedSite, after, limit).stream()
            .map(r -> new OutboxRow(r.cursor(), r.task(), r.execution(), r.detector(), r.id())).toList();
    }

    private static VisionPluginEventManager.Scope scope(Binding b) {
        return new VisionPluginEventManager.Scope(b.site, b.task, b.execution, b.detector, b.attempt);
    }

    static Rejected rejected(VisionPluginEventManager.Rejection failure) {
        return reject(failure.getMessage(), failure.status());
    }

    static Receipt receipt(VisionPluginEventManager.Receipt r) {
        return new Receipt(r.cursor(), r.id(), r.digest(), r.at());
    }

    record Event(String id, String canonical, String digest) {
        VisionPluginEventManager.Event acceptedEvent() {
            return new VisionPluginEventManager.Event(id, canonical, digest);
        }
    }

    static Event parse(Binding binding, byte[] bytes) {
        if (bytes == null || bytes.length < 2 || bytes.length > MAX_PAYLOAD) throw reject("INVALID_EVENT", 400);
        try {
            var root = JSON.readTree(bytes);
            if (!fields(root, Set.of("specversion", "id", "type", "source", "time", "data"), 6)
                || !"1.0".equals(str(root, "specversion")) || !"voglander.vision.detected.v1".equals(str(root, "type"))
                || !id(str(root, "id")) || !validTime(str(root, "time"))) throw reject("INVALID_EVENT", 400);
            var data = root.path("data");
            if (!fields(data, Set.of("detectionType", "confidence", "objects", "evidenceRef", "result"), 2)
                || !detectorName(str(data, "detectionType")) || !unit(data.path("confidence"))) throw reject("INVALID_EVENT", 400);
            if (!("urn:voglander:execution:" + binding.execution).equals(str(root, "source"))
                || !binding.detector.equals(str(data, "detectionType"))) throw reject("BINDING_MISMATCH", 403);
            // Evidence is platform-derived. No unverified reference or arbitrary external location is persisted.
            if (data.has("evidenceRef")) throw reject("EVIDENCE_UNAVAILABLE", 422);
            if (data.has("result") && (!data.path("result").isObject() || data.path("result").size() > 64))
                throw reject("INVALID_EVENT", 400);
            if (data.has("objects")) {
                var objects = data.path("objects");
                if (!objects.isArray() || objects.size() > 256) throw reject("INVALID_EVENT", 400);
                for (var obj : objects) {
                    if (!fields(obj, Set.of("class", "bbox"), 1) || !detectorName(str(obj, "class"))) throw reject("INVALID_EVENT", 400);
                    if (obj.has("bbox")) {
                        var bbox = obj.path("bbox");
                        if (!bbox.isArray() || bbox.size() != 4) throw reject("INVALID_EVENT", 400);
                        for (var item : bbox) if (!unit(item)) throw reject("INVALID_EVENT", 400);
                    }
                }
            }
            var canonical = JSON.writeValueAsBytes(canonical(root));
            return new Event(str(root, "id"), new String(canonical, java.nio.charset.StandardCharsets.UTF_8),
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical)));
        } catch (IOException | DateTimeException | ArithmeticException ex) {
            throw reject("INVALID_EVENT", 400);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            node.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), canonical(entry.getValue())));
            return JsonNodeFactory.instance.objectNode().setAll(sorted);
        }
        if (node.isArray()) {
            var out = JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> out.add(canonical(item)));
            return out;
        }
        if (node.isNumber()) {
            var decimal = node.decimalValue().stripTrailingZeros();
            if (Math.abs((long) decimal.scale()) > 1000) throw reject("INVALID_EVENT", 400);
            return DecimalNode.valueOf(decimal);
        }
        return node;
    }

    private static boolean fields(JsonNode node, Set<String> allowed, int minimum) {
        if (node == null || !node.isObject() || node.size() < minimum) return false;
        var names = node.fieldNames();
        while (names.hasNext()) if (!allowed.contains(names.next())) return false;
        return true;
    }

    private static String str(JsonNode obj, String key) { return obj.path(key).textValue(); }
    private static boolean id(String value) { return value != null && ID.matcher(value).matches(); }
    private static boolean detectorName(String value) {
        return value != null && value.length() <= 100 && DETECTOR.matcher(value).matches();
    }
    private static boolean validTime(String value) {
        if (value == null || !TIME.matcher(value).matches()) return false;
        // Instant normalizes leap seconds and midnight 24:00; reject rather than silently changing plugin timestamps.
        if (value.startsWith("0000") || value.substring(11, 13).equals("24") || value.substring(17, 19).equals("60")) return false;
        Instant.parse(value);
        return true;
    }
    private static boolean unit(JsonNode node) {
        return node.isNumber() && node.decimalValue().signum() >= 0 && node.decimalValue().compareTo(java.math.BigDecimal.ONE) <= 0;
    }
    private static Rejected reject(String code, int status) { return new Rejected(code, status); }

    // Retained only for PersistentVisionClipArchive and its existing Connection-bound event check.
    @FunctionalInterface interface Work<T> { T apply(Connection conn) throws SQLException; }

    <T> T transaction(Work<T> work) throws SQLException {
        try (var conn = source.getConnection()) {
            conn.setAutoCommit(false);
            try {
                // Take the same write lock before reading execution or event state. Counter order therefore matches commit order.
                write(conn, "UPDATE tb_vision_plugin_event_sequence SET event_cursor = event_cursor WHERE counter_id = 1");
                T result = work.apply(conn);
                conn.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try { conn.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        }
    }

    static PreparedStatement query(Connection conn, String text, Object... args) throws SQLException {
        var p = conn.prepareStatement(text);
        try {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            return p;
        } catch (SQLException | RuntimeException failure) {
            try { p.close(); } catch (SQLException close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    static void write(Connection conn, String text, Object... args) throws SQLException {
        try (var p = query(conn, text, args)) { p.executeUpdate(); }
    }
}
