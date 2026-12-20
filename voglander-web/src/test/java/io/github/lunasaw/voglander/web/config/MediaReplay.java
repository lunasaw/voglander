package io.github.lunasaw.voglander.web.config;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.servlet.HandlerMapping;

/** Includes only explicitly executed media steps in the assertion count. Reads shared fixtures without replaying them. */
final class MediaReplay {
    private static final String V4 = "6dd606ff555837ffb26a1ff3d434a660cdc782e9073bd8035bc9e6038968d71f";
    private final MockMvc mvc;
    private final Map<String, JSONObject> steps = new HashMap<>();
    private final Map<Long, String> endpoints = new HashMap<>();
    private final Map<String, String> variables = new HashMap<>(Map.of("qaToken", "synthetic"));
    private final Set<String> executed = new HashSet<>();
    private final Set<String> routes = new HashSet<>();
    private final List<Map<String, Object>> results = new ArrayList<>();

    MediaReplay(MockMvc mvc) throws Exception {
        this.mvc = mvc;
        assertEquals(V4, System.getenv("VOG_APIFOX_SHA256"));
        byte[] bytes = Files.readAllBytes(Path.of(System.getenv("VOG_APIFOX_CONTRACT")));
        assertEquals(V4, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        var input = JSON.parseObject(bytes);
        assertEquals("vog-paired-287-v4", input.getString("version"));
        assertEquals(6629203, input.getIntValue("projectId"));
        assertEquals(6336767, input.getIntValue("branchId"));
        for (var e : input.getList("endpoints", JSONObject.class)) {
            endpoints.put(e.getLong("id"), e.getString("method") + " " + e.getString("path"));
        }
        for (var s : input.getList("scenarioIndex", JSONObject.class)) {
            for (var t : s.getList("steps", JSONObject.class)) {
                if (!t.getBooleanValue("disable")) {
                    assertNull(steps.put(s.getString("id") + "/" + t.getString("number"), t));
                }
            }
        }
    }

    private String resolve(String template) {
        for (var v : variables.entrySet()) template = template.replace("{{" + v.getKey() + "}}", v.getValue());
        assertFalse(template.contains("{{"));
        return template;
    }

    JSONObject body(int scenario, int step) {
        var request = steps.get(scenario + "/" + step).getJSONObject("customHttpRequest");
        return JSON.parseObject(resolve(request.getJSONObject("requestBody").getString("data")));
    }

    void bind(String key, String value) {
        assertNotNull(value);
        variables.put(key, value);
    }

    JSONObject run(int scenario, int step) throws Exception {
        String id = scenario + "/" + step;
        assertTrue(executed.add(id), id);
        var row = steps.get(id);
        var q = row.getJSONObject("customHttpRequest");
        String method = q.getString("method");
        var uri = URI.create("http://127.0.0.1:19091" + resolve(q.getString("path")));
        var req = MockMvcRequestBuilders.request(HttpMethod.valueOf(method.toUpperCase(Locale.ROOT)), uri)
            .servletPath(uri.getRawPath()).locale(Locale.ENGLISH);
        var body = q.getJSONObject("requestBody");
        if (!"none".equals(body.getString("type"))) {
            req.contentType(body.getString("type")).content(resolve(body.getString("data")));
        }
        for (var h : q.getJSONObject("parameters").getList("header", JSONObject.class)) {
            if (!h.getBooleanValue("enable")) continue;
            String key = h.getString("name");
            String value = resolve(h.getString("value"));
            if ("Content-Type".equalsIgnoreCase(key)) req.contentType(value);
            else req.header(key, value);
        }
        var result = mvc.perform(req).andReturn();
        String route = method + " " + result.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        assertEquals(endpoints.get(row.getLong("endpointId")), route, id);
        routes.add(route);
        var processors = q.getList("postProcessors", JSONObject.class);
        assertEquals(1, processors.size(), id);
        var p = processors.get(0);
        assertEquals("customScript", p.getString("type"));
        assertTrue(p.getBooleanValue("enable"));
        var response = result.getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        var headers = response.getHeaderNames().stream()
            .map(k -> Map.of("key", k, "value", response.getHeader(k))).toList();
        results.add(Map.of("id", id, "method", method, "url", uri.toString(), "headers", headers,
            "code", response.getStatus(), "body", text, "script", p.getString("data"), "variables", Map.copyOf(variables)));
        return text.startsWith("{") ? JSON.parseObject(text) : null;
    }

    void verify(int count, int distinct, int assertions) throws Exception {
        assertEquals(count, executed.size());
        assertEquals(distinct, routes.size());
        ExternalApiReplay.verifyAssertions(results, distinct, count, assertions);
    }
}
