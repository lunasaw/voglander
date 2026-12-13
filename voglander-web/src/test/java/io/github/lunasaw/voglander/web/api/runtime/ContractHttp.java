package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPatternParser;

/** Resolves a frozen mock to its endpoint, then checks a real loopback request. No run-time bodies are retained. */
final class ContractHttp {
    private static final Pattern FIELD = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,54}");
    private static final Pattern OPAQUE = Pattern.compile("[0-9a-fA-F]{12}");
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<Long, JSONObject> endpoints = new HashMap<>();
    private final Map<Long, JSONObject> mocks = new HashMap<>();
    private final JSONArray observations = new JSONArray();
    private final JSONObject measurements = new JSONObject();
    private final JSONObject bindings;
    private final String digest;
    private final int port;
    final ContractRequests cases;
    String member;

    ContractHttp(int port) throws Exception {
        this.port = port;
        var path = Path.of(System.getenv("VOG_APIFOX_CONTRACT"));
        assertTrue(Files.isRegularFile(path) && !Files.isSymbolicLink(path));
        byte[] bytes = Files.readAllBytes(path);
        digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertEquals(System.getenv("VOG_APIFOX_SHA256"), digest, "Wrong contract SHA-256");
        var contract = JSON.parseObject(bytes);
        assertEquals(6629203, contract.getIntValue("projectId"));
        assertEquals(6336767, contract.getIntValue("branchId"));
        for (var row : contract.getJSONArray("endpoints").toJavaList(JSONObject.class)) {
            assertNull(endpoints.put(row.getLong("id"), row), "Duplicate endpoint");
        }
        for (var mock : contract.getJSONArray("mocks").toJavaList(JSONObject.class)) {
            assertNull(mocks.put(mock.getLong("id"), mock), "Duplicate mock");
        }
        bindings = contract.getJSONObject("bindings");
        cases = new ContractRequests(contract, endpoints, mocks);
        assertTrue(mocks.keySet().containsAll(bindings.values().stream().map(n -> ((Number) n).longValue()).toList()));
    }

    private JSONObject source(String key) {
        var mock = mocks.get(bindings.getLong(key));
        assertNotNull(mock, key);
        var selectors = mock.getJSONArray("conditions").toJavaList(JSONObject.class).stream()
            .filter(c -> "header".equals(c.get("location")) && "X-Voglander-Scenario".equals(c.get("name"))
                && "equal".equals(c.get("comparison")) && c.getBooleanValue("enable")).toList();
        assertEquals(1, selectors.size(), key);
        if (key.startsWith("pair:")) assertEquals("v287:" + key, selectors.get(0).get("value"), key);
        return mock;
    }

    JSONObject conditions(String key, String... fields) {
        var body = new JSONObject();
        for (var c : source(key).getJSONArray("conditions").toJavaList(JSONObject.class)) {
            if ("body".equals(c.get("location"))) {
                assertTrue(c.getBooleanValue("enable") && "equal".equals(c.get("comparison")));
                assertNull(body.put(c.getString("name"), c.get("value")));
            }
        }
        assertEquals(Set.of(fields), body.keySet());
        return body;
    }

    String text(String key) {
        return source(key).getJSONObject("response").getString("bodyData");
    }

    JSONObject expected(String key) {
        return JSON.parseObject(text(key));
    }

    byte[] binary(String key, String type) throws Exception {
        var response = source(key).getJSONObject("response");
        var headers = new HashMap<String, String>();
        for (var header : response.getJSONArray("headers").toJavaList(JSONObject.class)) {
            assertNull(headers.put(header.getString("key"), header.getString("value")));
        }
        assertEquals("base64", headers.get("Content-Transfer-Encoding"));
        assertEquals(type, headers.get("Content-Type"));
        var bytes = Base64.getDecoder().decode(response.getString("bodyData"));
        assertTrue(bytes.length > 0);
        if (key.startsWith("pair:") || headers.containsKey("X-Fixture-SHA256")) {
            assertEquals(headers.get("X-Fixture-SHA256"),
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        }
        return bytes;
    }

    void checkBytes(Reply reply, String type, byte[] expected) {
        assertEquals(reply.trace.get("expectedHttp"), reply.status);
        assertEquals(type, reply.type);
        assertArrayEquals(expected, reply.bytes);
        reply.trace.put("check", "exact-bytes");
        reply.trace.put("byteCount", reply.bytes.length);
    }

    record Reply(String key, int status, String type, byte[] bytes, JSONObject trace) {
        JSONObject json() {
            assertTrue(type.startsWith("application/json"), key);
            return JSON.parseObject(bytes);
        }
    }

    Reply send(String key, String method, String path, String token, Object body, String idempotency) throws Exception {
        var mock = source(key);
        var endpoint = endpoints.get(mock.getLong("apiDetailId"));
        assertNotNull(endpoint, key);
        assertEquals(method.toLowerCase(java.util.Locale.ROOT), endpoint.get("method"), key);
        var uri = URI.create("http://127.0.0.1:" + port + path);
        assertEquals("127.0.0.1", uri.getHost());
        assertEquals(port, uri.getPort());
        assertTrue(path.startsWith("/") && PathPatternParser.defaultInstance.parse(endpoint.getString("path"))
            .matches(PathContainer.parsePath(uri.getRawPath())), key);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20));
        if (token != null) request.header("Authorization", "Bearer " + token);
        Map<String, String> extraHeaders = new HashMap<>();
        if (idempotency != null) extraHeaders.put("Idempotency-Key", idempotency);
        if (key.equals("pair:plugin:stream") || key.equals("pair:plugin:streamIdle")) extraHeaders.put("Last-Event-ID", cases.header(key, "Last-Event-ID"));
        extraHeaders.forEach(request::header);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(JSON.toJSONBytes(body, JSONWriter.Feature.WriteNulls)));
        var trace = JSONObject.of("key", key, "mockId", mock.get("id"), "endpointId", endpoint.get("id"),
            "method", method, "path", endpoint.get("path"), "bearer", token != null,
            "idempotency", idempotency != null, "expectedHttp", mock.getJSONObject("response").get("code"));
        if (body instanceof Map<?, ?> map) trace.put("requestFields", fieldNames(map));
        cases.link(trace, key, path, token != null, token != null && token.equals(member), body, extraHeaders);
        observations.add(trace);
        var result = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        String type = result.headers().firstValue("Content-Type").orElse("");
        trace.put("actualHttp", result.statusCode());
        trace.put("contentType", type);
        trace.put("noStore", result.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        trace.put("observedShape", shape(type, result.body(), body));
        var reply = new Reply(key, result.statusCode(), type, result.body(), trace);
        if (type.startsWith("application/json") && result.body().length > 0 && result.body()[0] == '{') {
            var root = reply.json();
            trace.put("responseFields", fieldNames(root));
            if (root.get("code") instanceof Number || root.getString("code") != null
                && root.getString("code").matches("[A-Z_]{1,64}")) trace.put("actualCode", root.get("code"));
            if (root.get("data") instanceof Map<?, ?> map) trace.put("dataFields", fieldNames(map));
        }
        return reply;
    }

    private static String field(Object key) {
        String name = String.valueOf(key);
        return FIELD.matcher(name).matches() && !OPAQUE.matcher(name).find() ? name : "*";
    }

    private static List<String> fieldNames(Map<?, ?> data) {
        return data.keySet().stream().map(ContractHttp::field).distinct().sorted().toList();
    }

    private static Map<String, Set<String>> shape(String type, byte[] bytes, Object request) {
        Map<String, Set<String>> fields = new TreeMap<>();
        if (bytes.length == 0) fields.put("$", Set.of("empty"));
        else if (!type.startsWith("application/json")) fields.put("$", Set.of("non-json"));
        else collectTypes(fields, "$", JSON.parse(bytes), 0);
        if (request != null) collectTypes(fields, "request", request, 0);
        return fields;
    }

    private static void collectTypes(Map<String, Set<String>> fields, String path, Object value, int level) {
        String type;
        if (level > 16) type = "nested";
        else if (value == null) type = "null";
        else if (value instanceof Map<?, ?> object) {
            type = "object";
            object.forEach((name, item) -> collectTypes(fields, path + "." + field(name), item, level + 1));
        } else if (value instanceof List<?> items) {
            type = "array";
            for (Object item : items) collectTypes(fields, path + "[]", item, level + 1);
        } else if (value instanceof Boolean) type = "boolean";
        else if (value instanceof Number number) type = number.doubleValue() % 1 == 0 ? "integer" : "number";
        else type = "string";
        fields.computeIfAbsent(path, ignored -> new TreeSet<>()).add(type);
    }

    void replay(String key, String token, String task, String observation) throws IOException {
        var mock = source(key);
        var endpoint = endpoints.get(mock.getLong("apiDetailId"));
        assertEquals("/tianyan/v1/feed", endpoint.get("path"));
        assertEquals("get", endpoint.get("method"));
        assertEquals(200, mock.getJSONObject("response").get("code"));
        var path = cases.path(key);
        var trace = JSONObject.of("key", key, "mockId", mock.get("id"), "endpointId", endpoint.get("id"),
            "method", "GET", "path", endpoint.get("path"), "bearer", true, "expectedHttp", 200);
        cases.link(trace, key, path, true, token.equals(member), null, Map.of());
        observations.add(trace);
        // RuntimeHttp validates HTTP 200, Content-Type, read timeout, event IDs, cursor and final ready frame.
        var runtime = new RuntimeHttp(port, JSONObject.of("GET " + endpoint.getString("path"), 200));
        runtime.replay(path, token, task, observation);
        trace.put("actualHttp", 200);
        trace.put("observedShape", Map.of("$", List.of("non-json")));
        trace.put("check", "sse-replay");
    }

    JSONObject envelope(Reply reply) {
        var reference = expected(reply.key);
        reply.trace.put("expectedCode", reference.get("code"));
        assertEquals(reply.trace.get("expectedHttp"), reply.status, reply.key);
        var actual = reply.json();
        assertEquals(reference.get("code"), actual.get("code"), reply.key);
        if (reference.containsKey("msg")) assertTrue(reference.get("msg").equals(actual.get("msg")), reply.key + " msg");
        assertEquals(reference.containsKey("data"), actual.containsKey("data"), reply.key);
        reply.trace.put("check", "envelope");
        return actual;
    }

    JSONObject json(String key, String method, String path, String token, Object body) throws Exception {
        return envelope(send(key, method, path, token, body, null));
    }

    void matches(Reply reply) {
        var actual = envelope(reply);
        assertTrue(expected(reply.key).equals(actual), reply.key + " fixed fields");
        reply.trace.put("check", "exact");
    }

    void exact(String key, String method, String path, String token, Object body) throws Exception {
        matches(send(key, method, path, token, body, null));
    }

    void measure(String key, long number) {
        measurements.put(key, number);
    }

    void registration(String name, String flag, List<String> keys, Set<String> active) throws IOException {
        var catalog = new JSONArray();
        int registered = 0;
        for (var key : keys) {
            var mock = source(key);
            var endpoint = endpoints.get(mock.getLong("apiDetailId"));
            assertTrue(endpoint.getString("path").startsWith("/api/v1/vision/plugins/tasks"));
            String method = endpoint.getString("method").toUpperCase(java.util.Locale.ROOT);
            boolean present = active.contains(method + " " + endpoint.getString("path"));
            if (present) registered++;
            catalog.add(JSONObject.of("key", key, "mockId", mock.get("id"), "endpointId", endpoint.get("id"),
                "method", method, "path", endpoint.get("path"), "registered", present));
        }
        measurements.put("flag", flag);
        measurements.put("routes", catalog);
        record(name);
        if (!active.isEmpty()) assertEquals(keys.size(), registered, flag);
    }

    void record(String name) throws IOException {
        var output = Path.of("target", "apifox-evidence");
        Files.createDirectories(output);
        var document = JSONObject.of("contractSha256", digest, "case", name, "requests", observations, "metrics", measurements);
        Files.write(output.resolve(name + ".json"), JSON.toJSONBytes(document), StandardOpenOption.CREATE_NEW);
    }
}
