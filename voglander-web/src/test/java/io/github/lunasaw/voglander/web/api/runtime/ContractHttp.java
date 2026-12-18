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
import java.util.Map;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPatternParser;

/** Resolves a frozen mock to its endpoint, then checks a real loopback request. No run-time bodies are retained. */
final class ContractHttp {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<Long, JSONObject> endpoints = new HashMap<>();
    private final Map<Long, JSONObject> mocks = new HashMap<>();
    private final JSONArray observations = new JSONArray();
    private final JSONObject bindings;
    private final String digest;
    private final int port;
    final ContractRequests cases;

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
        assertEquals("vog-paired-287-v4", contract.getString("version"));
        for (var row : contract.getJSONArray("endpoints").toJavaList(JSONObject.class)) {
            assertNull(endpoints.put(row.getLong("id"), row), "Duplicate endpoint");
        }
        for (var mock : contract.getJSONArray("mocks").toJavaList(JSONObject.class)) {
            assertNull(mocks.put(mock.getLong("id"), mock), "Duplicate mock");
        }
        bindings = contract.getJSONObject("bindings");
        cases = new ContractRequests(contract);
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

    JSONObject expected(String key) {
        return JSON.parseObject(source(key).getJSONObject("response").getString("bodyData"));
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

    Reply send(String key, String method, String path, String token, Object body) throws Exception {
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
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(JSON.toJSONBytes(body, JSONWriter.Feature.WriteNulls)));
        var trace = JSONObject.of("key", key, "mockId", mock.get("id"), "endpointId", endpoint.get("id"),
            "method", method, "path", endpoint.get("path"), "bearer", token != null,
            "expectedHttp", mock.getJSONObject("response").get("code"));
        cases.link(trace, key, path, token != null, body);
        observations.add(trace);
        var result = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        String type = result.headers().firstValue("Content-Type").orElse("");
        trace.put("actualHttp", result.statusCode());
        trace.put("contentType", type);
        trace.put("noStore", result.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return new Reply(key, result.statusCode(), type, result.body(), trace);
    }

    JSONObject envelope(Reply reply) {
        var reference = expected(reply.key);
        reply.trace.put("expectedCode", reference.get("code"));
        assertEquals(reply.trace.get("expectedHttp"), reply.status, reply.key);
        var actual = reply.json();
        assertEquals(reference.get("code"), actual.get("code"), reply.key);
        reply.trace.put("actualCode", actual.get("code"));
        if (reference.containsKey("msg")) assertTrue(reference.get("msg").equals(actual.get("msg")), reply.key + " msg");
        assertEquals(reference.containsKey("data"), actual.containsKey("data"), reply.key);
        reply.trace.put("check", "envelope");
        return actual;
    }

    JSONObject json(String key, String method, String path, String token, Object body) throws Exception {
        return envelope(send(key, method, path, token, body));
    }

    void matches(Reply reply) {
        var actual = envelope(reply);
        assertTrue(expected(reply.key).equals(actual), reply.key + " fixed fields");
        reply.trace.put("check", "exact");
    }

    void exact(String key, String method, String path, String token, Object body) throws Exception {
        matches(send(key, method, path, token, body));
    }

    void record(String name) throws IOException {
        var output = Path.of("target", "apifox-evidence");
        Files.createDirectories(output);
        writeEvidence(output.resolve(name + ".json"), name, System.getProperty("voglander.paired.run"),
            digest, observations);
    }

    static void writeEvidence(Path path, String name, String run, String digest, JSONArray observations)
            throws IOException {
        if (run == null || !run.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Missing or invalid private run identity");
        }
        var document = JSONObject.of("runId", run, "contractSha256", digest, "case", name, "requests", observations);
        Files.write(path, JSON.toJSONBytes(document), StandardOpenOption.CREATE_NEW);
    }
}
