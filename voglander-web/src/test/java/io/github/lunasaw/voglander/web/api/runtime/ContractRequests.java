package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.web.util.UriComponentsBuilder;

/** Only read static data from the freeze. Never run an exported script or use an exported host. */
final class ContractRequests {
    private static final Set<String> ROLE_FIELDS = Set.of("name", "status", "remark", "permissions");
    private final List<JSONObject> scenarios;
    private final Map<String, List<JSONObject>> examples = new HashMap<>();
    private final Map<String, String> rolePaths = new HashMap<>();

    ContractRequests(JSONObject input) {
        scenarios = input.getJSONArray("pairedScenarios").toJavaList(JSONObject.class);
        for (var example : input.getJSONArray("requestCases").toJavaList(JSONObject.class)) {
            examples.computeIfAbsent(example.getString("binding"), ignored -> new ArrayList<>()).add(example);
        }
    }

    // Several exported PUT steps share a binding. Identify the write by its resulting state, not its position.
    JSONObject roleWrite(String binding, JSONObject state) {
        var roles = scenarios.stream().filter(s -> s.getIntValue("id") == 9148642).toList();
        assertEquals(1, roles.size());
        var matches = new ArrayList<JSONObject>();
        for (var step : roles.get(0).getJSONArray("steps").toJavaList(JSONObject.class)) {
            if (!binding.equals(step.get("binding"))) continue;
            assertEquals(false, step.get("disable"));
            var request = step.getJSONObject("customHttpRequest");
            boolean create = "pair:role:created".equals(binding);
            assertEquals(create ? "post" : "put", request.get("method"));
            assertEquals(create ? "/system/role" : "/system/role/{{p287RoleId}}", request.get("path"));
            var body = body(request);
            assertEquals(ROLE_FIELDS, body.keySet());
            if (state == null || ROLE_FIELDS.stream().allMatch(k -> Objects.equals(body.get(k), state.get(k)))) {
                matches.add(body);
            }
        }
        assertEquals(1, matches.size(), binding);
        return matches.get(0);
    }

    private JSONObject request(String key) {
        var rows = examples.getOrDefault(key, List.of());
        assertEquals(1, rows.size(), key);
        return rows.get(0).getJSONObject("customHttpRequest");
    }

    JSONObject body(String key) {
        return body(request(key));
    }

    JSONObject body(String key, long id) {
        var matches = examples.getOrDefault(key, List.of()).stream().filter(e -> e.getLongValue("id") == id).toList();
        assertEquals(1, matches.size(), key);
        return body(matches.get(0).getJSONObject("customHttpRequest"));
    }

    private JSONObject body(JSONObject request) {
        var body = request.getJSONObject("requestBody");
        if ("none".equals(body.get("type"))) return null;
        assertEquals("application/json", body.get("type"));
        return JSON.parseObject(body.getString("data"));
    }

    void bindRole(long fixtureId, long actualId) {
        assertTrue(fixtureId > 0 && actualId > 0);
        assertNull(rolePaths.put("/system/role/" + fixtureId, "/system/role/" + actualId));
    }

    String path(String key) {
        return request(key).getString("path");
    }

    // Only canonical requests may receive credit for an example. All retained examples use the admin principal.
    void link(JSONObject trace, String key, String path, boolean authenticated, Object body) {
        for (var example : examples.getOrDefault(key, List.of())) {
            var request = example.getJSONObject("customHttpRequest");
            String raw = request.getString("path");
            if (!rolePaths.getOrDefault(raw, raw).equals(path) || !Objects.equals(body(request), body)) continue;
            var auth = request.getJSONObject("auth");
            if (!authenticated || !"bearer".equals(auth.get("type"))
                || !"{{qaToken}}".equals(auth.getJSONObject("bearer").get("token"))) continue;
            assertEquals(trace.get("mockId"), example.get("mockId"), key);
            assertEquals(trace.get("endpointId"), example.get("endpointId"), key);
            assertEquals(trace.get("method"), request.getString("method").toUpperCase(java.util.Locale.ROOT), key);
            assertTrue(request.getJSONObject("commonParameters").isEmpty());
            var parameters = request.getJSONObject("parameters");
            assertTrue(parameters.getJSONArray("cookie").isEmpty() && parameters.getJSONArray("header").isEmpty());
            var uri = UriComponentsBuilder.fromPath(trace.getString("path"));
            var values = new HashMap<String, String>();
            for (var field : parameters.getJSONArray("path").toJavaList(JSONObject.class)) {
                assertTrue(field.getBooleanValue("enable"));
                assertTrue(trace.getString("path").contains("{" + field.getString("name") + "}"));
                assertNull(values.put(field.getString("name"), field.getString("value")));
            }
            for (var field : parameters.getJSONArray("query").toJavaList(JSONObject.class)) {
                assertTrue(field.getBooleanValue("enable"));
                uri.queryParam(field.getString("name"), field.getString("value"));
            }
            assertEquals(raw, uri.buildAndExpand(values).encode().toUriString(), key);
            assertNull(trace.put("requestCaseId", example.get("id")), "Ambiguous request case");
            trace.put("responseId", example.get("responseId"));
            trace.put("requestMatch", path.equals(raw) ? "exact" : "bound-identifiers");
            trace.put("actor", "principal");
        }
    }
}
