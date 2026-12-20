package io.github.lunasaw.voglander.web.config;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

/** Only scripts from the reviewed, byte-pinned #287 export may be run. No HTTP runner or saved responses. */
public final class ExternalApiReplay {
    private static final String V4 = "6dd606ff555837ffb26a1ff3d434a660cdc782e9073bd8035bc9e6038968d71f";
    private static final String PROJECTION = "bc5cf8bc7b507e2f7f8d2ee02ab23b2791504cb8527b99eca6a537da28bb0de1";
    private static final String ORIGIN = "http://127.0.0.1:19091";
    private static final String STAMP = "287";
    private final MockMvc mvc;
    private JSONObject lastResponse;
    private final Map<String, JSONObject> steps = new HashMap<>();
    private final Map<String, String> scripts = new HashMap<>();
    private final Map<String, String> variables = new HashMap<>(Map.of("qaStamp", STAMP, "qaToken", "synthetic"));
    private final Set<String> routes = new HashSet<>();
    private final Set<String> requests = new HashSet<>();
    private final List<Map<String, Object>> results = new ArrayList<>();

    ExternalApiReplay(MockMvc mvc, boolean verifyExport) throws Exception {
        this(mvc, verifyExport, "external-287.json", PROJECTION, 115);
    }

    ExternalApiReplay(MockMvc mvc, boolean verifyExport, String filename, String sha, int size) throws Exception {
        this.mvc = mvc;
        var file = Path.of("scripts/backend-regression", filename);
        var input = read(Files.exists(file) ? file : Path.of("..").resolve(file), sha);
        assertEquals(V4, input.getString("sha256"));
        for (var row : input.getList("steps", JSONObject.class)) {
            assertNull(steps.put(row.getString("scenarioId") + "/" + row.getString("number"), row));
        }
        assertEquals(size, steps.size());
        if (verifyExport) loadScripts();
    }

    private static JSONObject read(Path path, String sha) throws Exception {
        byte[] bytes = Files.readAllBytes(path);
        assertEquals(sha, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        var input = JSON.parseObject(bytes);
        assertEquals("vog-paired-287-v4", input.getString("version"));
        assertEquals(6629203, input.getIntValue("projectId"));
        assertEquals(6336767, input.getIntValue("branchId"));
        return input;
    }

    private void loadScripts() throws Exception {
        assertEquals(V4, System.getenv("VOG_APIFOX_SHA256"));
        var input = read(Path.of(System.getenv("VOG_APIFOX_CONTRACT")), V4);
        var endpoints = new HashMap<Long, String>();
        for (var e : input.getList("endpoints", JSONObject.class)) {
            endpoints.put(e.getLong("id"), e.getString("method") + " " + e.getString("path"));
        }
        for (var s : input.getList("scenarioIndex", JSONObject.class)) {
            for (var t : s.getList("steps", JSONObject.class)) {
                String id = s.getString("id") + "/" + t.getString("number");
                var row = steps.get(id);
                if (row == null) continue;
                assertFalse(t.getBooleanValue("disable"), id);
                assertEquals(t.getLong("requestId"), row.getLong("requestId"), id);
                assertEquals(t.getLong("endpointId"), row.getLong("endpointId"), id);
                assertEquals(endpoints.get(t.getLong("endpointId")), row.getString("route"), id);
                var q = t.getJSONObject("customHttpRequest");
                for (var key : List.of("method", "path", "requestBody")) assertEquals(q.get(key), row.get(key), id);
                assertEquals(q.getJSONObject("parameters").get("header"), row.get("headers"), id);
                var processors = q.getList("postProcessors", JSONObject.class);
                assertEquals(1, processors.size(), id);
                var p = processors.get(0);
                assertEquals("customScript", p.getString("type"));
                assertTrue(p.getBooleanValue("enable"));
                assertNull(scripts.put(id, p.getString("data")));
            }
        }
        assertEquals(steps.keySet(), scripts.keySet());
    }

    private String resolve(String template) {
        String result = template;
        for (var entry : variables.entrySet()) result = result.replace("{{" + entry.getKey() + "}}", entry.getValue());
        assertFalse(result.contains("{{"));
        return result;
    }

    JSONObject body(int scenario, int n) {
        var q = steps.get(scenario + "/" + n);
        return JSON.parseObject(resolve(q.getJSONObject("requestBody").getString("data")));
    }

    JSONObject lastResponse() {
        assertNotNull(lastResponse);
        return lastResponse;
    }

    String run(int scenario, int n) throws Exception {
        String id = scenario + "/" + n;
        assertTrue(requests.add(id), id);
        var row = steps.get(id);
        assertNotNull(row, id);
        String path = resolve(row.getString("path"));
        String method = row.getString("method");
        var uri = URI.create(ORIGIN + path);
        var req = MockMvcRequestBuilders.request(HttpMethod.valueOf(method.toUpperCase(java.util.Locale.ROOT)), uri)
            .servletPath(uri.getRawPath());
        var body = row.getJSONObject("requestBody");
        if (!"none".equals(body.getString("type"))) {
            req.contentType(body.getString("type")).content(resolve(body.getString("data")));
        }
        for (var h : row.getList("headers", JSONObject.class)) {
            if (h.getBooleanValue("enable")) req.header(h.getString("name"), resolve(h.getString("value")));
        }
        var result = mvc.perform(req).andReturn();
        String route = method + " " + result.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        assertEquals(row.getString("route"), route, id);
        routes.add(route);
        var handler = assertInstanceOf(HandlerMethod.class, result.getHandler());
        var response = result.getResponse();
        assertEquals(row.getIntValue("status"), response.getStatus(), id);
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        var before = Map.copyOf(variables);
        lastResponse = row.containsKey("code") ? JSON.parseObject(text) : null;
        if (lastResponse != null) {
            var json = lastResponse;
            assertEquals(row.get("code"), json.get("code"), id);
            if (row.containsKey("bind")) {
                var identifier = assertInstanceOf(Number.class, json.get("data"));
                assertTrue(identifier.longValue() > 0);
                assertNull(variables.put(row.getString("bind"), identifier.toString()));
            }
            if (row.getBooleanValue("requiresData")) assertNotNull(json.get("data"), id);
        } else {
            switch (id) {
                case "9147889/2", "9148020/2" -> assertEquals("node-lab", JSON.parseObject(text).get("nodeId"));
                case "9148020/3" -> {
                    var json = JSON.parseObject(text);
                    assertEquals(body(scenario, n).get("type"), json.get("type"));
                    assertEquals("mock-correlation", json.get("correlationId"));
                    assertEquals("node-lab", json.get("nodeId"));
                    assertFalse(json.containsKey("code"));
                }
                case "9148020/4" -> assertTrue(text.isEmpty());
                case "9147890/24" -> {
                    var array = JSON.parseArray(text);
                    assertEquals(1, array.size());
                    assertEquals(body(scenario, 2).get("serverId"), array.getJSONObject(0).get("serverId"));
                }
                case "9147890/65" -> assertTrue(text.contains("qa.jpg"));
                case "9147890/75", "9147890/81", "9147890/82" -> assertTrue(text.contains("v=0"));
                default -> fail(id);
            }
        }
        if (!scripts.isEmpty()) {
            results.add(Map.of("id", id, "method", method, "url", ORIGIN + path,
                "code", response.getStatus(), "body", text, "script", scripts.get(id), "variables", before));
        }
        return handler.getMethod().getName();
    }

    void verify(int count, int distinct, int assertions) throws Exception {
        assertEquals(count, requests.size());
        assertEquals(distinct, routes.size());
        if (scripts.isEmpty()) return;
        assertEquals(count, results.size());
        verifyAssertions(results, distinct, count, assertions);
    }

    public static void verifyAssertions(List<Map<String, Object>> results, int distinct, int count,
                                        int assertions) throws Exception {
        assertEquals(count, results.size());
        // The dependency is pinned by scripts/backend-regression/runner/package-lock.json.
        var process = new ProcessBuilder("node", "-e", ASSERTIONS).redirectErrorStream(true).start();
        try {
            try (var pipe = process.getOutputStream()) {
                pipe.write(JSON.toJSONBytes(results));
            }
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "postman-sandbox timed out");
            String summary = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), summary);
            assertEquals(assertions + " assertions", summary.trim());
            System.out.println("Verified " + distinct + " routes, " + count + " requests: " + summary);
        } finally {
            process.destroyForcibly();
        }
    }

    private static final String ASSERTIONS = """
        const assert = require('node:assert/strict');
        assert.equal(require('postman-sandbox/package.json').version, '4.7.1');
        const steps = JSON.parse(require('node:fs').readFileSync(0, 'utf8'));
        require('postman-sandbox').createContext(async (err, sandbox) => {
          if (err) throw err;
          const checks = [];
          sandbox.on('execution.assertion', (_, rows) => checks.push(...rows));
          try {
            for (const s of steps) {
              const before = checks.length;
              const context = {request: {method:s.method, url:s.url},
                response:{code:s.code, header:s.headers || [], stream:Buffer.from(s.body)},
                _variables:{values:Object.entries(s.variables).map(([key,value])=>({key,value}))}};
              await new Promise((resolve,reject) => sandbox.execute(
                {listen:'test',script:{exec:[s.script]}}, {context,timeout:2000},
                (e,r) => e || r.return?.error ? reject(new Error(s.id + ' script failed')) : resolve()));
              const expected = s.script.split('pm.test(').length - 1;
              assert(expected > 0 && checks.length - before === expected, s.id + ' assertion count');
              for (const test of checks.slice(before)) {
                assert(test.passed === true && !test.skipped && !test.error, s.id + ' ' + test.name);
              }
            }
            console.log(checks.length + ' assertions');
          } finally { sandbox.dispose(); }
        });
        """;
}
