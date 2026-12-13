package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/** Exercise actual loopback HTTP. Retain only route templates, never tickets, credentials or bodies. */
final class RuntimeHttp {
    private final String origin;
    private final Map<String, Integer> expected;
    private final Map<String, PathPattern> patterns;
    private final Map<String, Integer> passed = new TreeMap<>();
    private final List<JSONObject> requests = new ArrayList<>();

    RuntimeHttp(int port, JSONObject routes) {
        origin = "http://127.0.0.1:" + port;
        expected = new LinkedHashMap<>();
        patterns = new LinkedHashMap<>();
        routes.keySet().forEach(key -> {
            expected.put(key, routes.getInteger(key));
            patterns.put(key, PathPatternParser.defaultInstance.parse(key.split(" ")[1]));
        });
    }

    private String route(String method, String path) {
        var requestPath = PathContainer.parsePath(URI.create(path).getRawPath());
        return patterns.entrySet().stream()
            .filter(e -> e.getKey().startsWith(method + " ") && e.getValue().matches(requestPath))
            .map(Map.Entry::getKey).findFirst().orElseGet(() -> {
                String safe = requestPath.value();
                assertTrue(List.of("/auth/login", "/business-settings/protocol-lab",
                    "/api/tianyan/v1/capabilities", "/tianyan/v1/capabilities").contains(safe), "Unregistered request");
                return method + " " + safe;
            });
    }

    private HttpURLConnection send(String method, String path, String token, JSONObject body, String key,
                                   int status) throws IOException {
        String template = route(method, path);
        var c = (HttpURLConnection) URI.create(origin + path).toURL().openConnection(Proxy.NO_PROXY);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        c.setConnectTimeout(3000);
        c.setReadTimeout(20000);
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        if (key != null) c.setRequestProperty("Idempotency-Key", key);
        if (body != null) {
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            try (var out = c.getOutputStream()) {
                out.write(JSON.toJSONBytes(body));
            }
        }
        int actual = c.getResponseCode();
        requests.add(JSONObject.of("route", template, "http", actual));
        assertEquals(status, actual, template);
        if (expected.containsKey(template) && status < 300) {
            assertEquals(expected.get(template), actual, template);
            passed.put(template, actual);
        }
        return c;
    }

    JSONObject json(String method, String path, String token, JSONObject body, String key, int status, Object code)
        throws IOException {
        var c = send(method, path, token, body, key, status);
        try (var input = status >= 400 ? c.getErrorStream() : c.getInputStream()) {
            assertTrue(c.getContentType().startsWith("application/json"));
            var result = JSON.parseObject(input);
            assertEquals(code, result.get("code"), route(method, path));
            requests.get(requests.size() - 1).put("code", code);
            if (status >= 400) assertNull(result.get("data"), route(method, path));
            return result.getJSONObject("data");
        } finally {
            c.disconnect();
        }
    }

    JSONObject get(String path, String token) throws IOException {
        return json("GET", path, token, null, null, 200, 0);
    }

    byte[] binary(String path, String token, String type) throws IOException {
        var c = send("GET", path, token, null, null, 200);
        try (var input = c.getInputStream()) {
            assertTrue(c.getContentType().startsWith(type));
            assertTrue(c.getHeaderField("Cache-Control").contains("no-store"));
            return input.readAllBytes();
        } finally {
            c.disconnect();
        }
    }

    void replay(String path, String token, String task, String observation) throws IOException {
        var c = send("GET", path, token, null, null, 200);
        try (var in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            assertTrue(c.getContentType().startsWith("text/event-stream"));
            String event = null, id = null;
            JSONObject data = null;
            boolean found = false;
            for (int lineNumber = 0; lineNumber < 200; lineNumber++) {
                String line = in.readLine();
                assertNotNull(line);
                if (line.startsWith("data:")) data = JSON.parseObject(line.substring(5));
                if (line.startsWith("event:")) event = line.substring(6);
                if (line.startsWith("id:")) id = line.substring(3);
                if (line.isEmpty() && data != null) {
                    assertEquals(event, data.getString("type"));
                    assertNotNull(id);
                    assertTrue(id.equals(data.getString("resumeCursor")));
                    if ("ready".equals(event)) {
                        assertTrue(found, "Missing replay of the persisted observation");
                        return;
                    }
                    assertEquals(task, data.getString("taskId"));
                    if ("observation.upsert".equals(event) && observation.equals(data.getString("entityId"))) {
                        assertEquals(1, data.getIntValue("revision"));
                        found = true;
                    }
                    data = null;
                    event = id = null;
                }
            }
            fail("Missing SSE ready frame");
        } finally {
            c.disconnect();
        }
    }

    void verifyAndReport(Path file, String version) throws IOException {
        assertEquals(expected, passed);
        var report = JSONObject.of("version", version, "routes", passed, "requests", requests);
        Files.writeString(file, JSON.toJSONString(report));
        passed.forEach((route, status) -> System.out.println("PASS " + route + " " + status));
    }
}
