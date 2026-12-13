package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import org.springframework.web.util.UriComponentsBuilder;

/** Static Apifox request examples. Only data is read. Never evaluate scripts or use an exported host. */
final class ContractRequests {
    private final List<JSONObject> pairedScenarios;
    private final Map<String, List<JSONObject>> examples = new HashMap<>();
    private final Map<String, String> substitutions = new HashMap<>();
    private final Map<String, String> rolePaths = new HashMap<>();
    private final Map<String, Long> clockShifts = new HashMap<>();
    private final Map<Boolean, Instant> windowEnds = new HashMap<>();

    record Variant(String path, JSONObject body, Map<String, String> headers) {}

    ContractRequests(JSONObject input, Map<Long, JSONObject> endpoints, Map<Long, JSONObject> mocks) {
        pairedScenarios = input.getJSONArray("pairedScenarios").toJavaList(JSONObject.class);
        var ids = new HashSet<Long>();
        for (var example : input.getJSONArray("requestCases").toJavaList(JSONObject.class)) {
            String key = example.getString("binding");
            assertTrue(ids.add(example.getLong("id")), "Duplicate request case");
            examples.computeIfAbsent(key, ignored -> new ArrayList<>()).add(example);
            assertEquals(input.getJSONObject("bindings").get(key), example.get("mockId"), key);
            var mock = mocks.get(example.getLong("mockId"));
            assertEquals(mock.get("apiDetailId"), example.get("endpointId"), key);
            var endpoint = endpoints.get(example.getLong("endpointId"));
            var request = example.getJSONObject("customHttpRequest");
            assertEquals(endpoint.getString("method"), request.getString("method"), key);
            assertTrue(request.getString("path").startsWith("/") && !request.getString("path").startsWith("//"));
            assertEquals(1, endpoint.getJSONArray("responses").toJavaList(JSONObject.class).stream()
                .filter(row -> example.getString("responseId").equals(row.getString("id"))
                    && mock.getJSONObject("response").get("code").equals(row.get("code"))).count(), key);
            assertTrue(request.getJSONObject("commonParameters").isEmpty());
            var parameters = request.getJSONObject("parameters");
            assertTrue(parameters.getJSONArray("cookie").isEmpty());
            var uri = UriComponentsBuilder.fromPath(endpoint.getString("path"));
            var values = new HashMap<String, String>();
            for (var field : parameters.getJSONArray("path").toJavaList(JSONObject.class)) {
                assertTrue(field.getBooleanValue("enable"));
                assertTrue(endpoint.getString("path").contains("{" + field.getString("name") + "}"));
                assertNull(values.put(field.getString("name"), field.getString("value")));
            }
            for (var field : parameters.getJSONArray("query").toJavaList(JSONObject.class)) {
                assertTrue(field.getBooleanValue("enable"));
                uri.queryParam(field.getString("name"), field.getString("value"));
            }
            assertTrue(uri.buildAndExpand(values).encode().toUriString().equals(request.getString("path").replace("%3A", ":")), key);
            var auth = request.getJSONObject("auth");
            if ("bearer".equals(auth.get("type"))) {
                var token = auth.getJSONObject("bearer").getString("token");
                assertTrue("{{qaToken}}".equals(token) || "{{qaMemberToken}}".equals(token));
            } else {
                assertEquals("noauth", auth.get("type"));
            }
        }
    }

    JSONObject roleWrite(int number, String binding) {
        var matches = pairedScenarios.stream().filter(s -> s.getIntValue("id") == 9148642).toList();
        assertEquals(1, matches.size());
        var step = matches.get(0).getJSONArray("steps").getJSONObject(number - 1);
        assertEquals(number, step.get("number"));
        assertEquals("p287-role-" + number, step.get("id"));
        assertEquals(false, step.get("disable"));
        assertEquals(binding, step.get("binding"));
        var request = step.getJSONObject("customHttpRequest");
        assertEquals(number == 3 ? "post" : "put", request.get("method"));
        assertEquals(number == 3 ? "/system/role" : "/system/role/{{p287RoleId}}", request.get("path"));
        return body(request);
    }

    private JSONObject request(String key) {
        assertNotNull(examples.get(key), key);
        assertEquals(1, examples.get(key).size(), key);
        return examples.get(key).get(0).getJSONObject("customHttpRequest");
    }

    JSONObject body(String key) {
        return body(request(key));
    }

    private JSONObject body(JSONObject request) {
        var body = request.getJSONObject("requestBody");
        if ("none".equals(body.get("type"))) return null;
        assertEquals("application/json", body.get("type"));
        return JSON.parseObject(body.getString("data"));
    }

    String header(String key, String name) {
        var value = headers(request(key)).get(name);
        assertNotNull(value, key);
        return value;
    }

    private Map<String, String> headers(JSONObject request) {
        var values = new HashMap<String, String>();
        for (var header : request.getJSONObject("parameters").getJSONArray("header").toJavaList(JSONObject.class)) {
            assertTrue(header.getBooleanValue("enable"));
            assertNull(values.put(header.getString("name"), header.getString("value")));
        }
        return values;
    }

    void bind(String fixture, String actual) {
        assertTrue(fixture != null && fixture.length() >= 16 && actual != null && actual.matches("[A-Za-z0-9_-]+"));
        var previous = substitutions.putIfAbsent(fixture, actual);
        assertTrue(previous == null || previous.equals(actual), "Conflicting runtime IDs");
    }

    private String resolve(String text) {
        for (var pair : substitutions.entrySet()) text = text.replace(pair.getKey(), pair.getValue());
        return text;
    }

    void bindRole(long fixtureId, long actualId) {
        assertTrue(fixtureId > 0 && actualId > 0);
        String actual = "/system/role/" + actualId;
        var prior = rolePaths.putIfAbsent("/system/role/" + fixtureId, actual);
        assertTrue(prior == null || prior.equals(actual), "Conflicting role IDs");
    }

    List<Variant> variants(String key) {
        assertNotNull(examples.get(key), key);
        return examples.get(key).stream().map(example -> example.getJSONObject("customHttpRequest"))
            .map(input -> new Variant(path(key, input), body(input), headers(input))).toList();
    }

    String path(String key) {
        return path(key, request(key));
    }

    private String path(String key, JSONObject request) {
        var raw = request.getString("path");
        if (rolePaths.containsKey(raw)) return rolePaths.get(raw);
        if (!raw.startsWith("/tianyan/v1/") || !raw.contains("?from=")) return resolve(raw);
        var range = new HashMap<String, String>();
        for (var pair : request.getJSONObject("parameters").getJSONArray("query").toJavaList(JSONObject.class)) {
            assertNull(range.put(pair.getString("name"), pair.getString("value")));
        }
        var from = Instant.parse(range.get("from"));
        var to = Instant.parse(range.get("to"));
        assertEquals(Duration.ofMinutes(15), Duration.between(from, to));
        // A new isolated database seeds the city events at first use. Empty-window examples precede that seed.
        var end = windowEnds.computeIfAbsent(key.endsWith("Empty"),
            empty -> Instant.ofEpochMilli(System.currentTimeMillis()).minusSeconds(empty ? 3600 : 0));
        var shift = Duration.between(to, end);
        clockShifts.put(key, shift.toMillis());
        return raw.replace(range.get("from").replace(":", "%3A"), from.plus(shift).toString().replace(":", "%3A"))
            .replace(range.get("to").replace(":", "%3A"), end.toString().replace(":", "%3A"));
    }

    // Non-canonical variants (other actions on a shared endpoint) never receive credit for an example.
    void link(JSONObject trace, String key, String path, boolean authenticated, boolean member,
              Object body, Map<String, String> headers) {
        for (var example : examples.getOrDefault(key, List.of())) {
            var request = example.getJSONObject("customHttpRequest");
            if (!path(key, request).equals(path) || !headers(request).equals(headers)) continue;
            if (authenticated != "bearer".equals(request.getJSONObject("auth").get("type"))) continue;
            var auth = request.getJSONObject("auth").getJSONObject("bearer");
            // qaToken is the active principal, including a synthetic task owner. qaMemberToken requires the member.
            if (authenticated && "{{qaMemberToken}}".equals(auth.get("token")) && !member) continue;
            var expected = body(request);
            if (expected != null) expected = JSON.parseObject(resolve(expected.toJSONString(JSONWriter.Feature.WriteNulls)));
            if (!Objects.equals(expected, body)) continue;
            assertNull(trace.put("requestCaseId", example.get("id")), "Ambiguous request case");
            trace.put("responseId", example.get("responseId"));
            trace.put("requestMatch", path.equals(request.get("path")) ? "exact" : "bound-identifiers");
            if (authenticated) trace.put("actor", member ? "member" : "principal");
            if (path.contains("?from=") && clockShifts.containsKey(key)) {
                trace.put("requestMatch", "bound-time-window");
                trace.put("windowSeconds", 900);
                trace.put("clockShiftMs", clockShifts.get(key));
            }
        }
    }
}
