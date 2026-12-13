package io.github.lunasaw.voglander.manager.service.impl;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;

import java.nio.charset.StandardCharsets;

/** Private metadata in tb_user.extend. No tokens, signatures or credentials are stored. */
final class SessionRevocations {
    private static final String KEY = "revokedSessionsV1";
    private static final int MAX_BYTES = 65_535; // MySQL TEXT limit, also enforced on SQLite and PostgreSQL.

    private SessionRevocations() {}

    static boolean contains(String extension, String id) {
        if (extension == null || extension.isBlank()) return false;
        return markers(read(extension)).containsKey(id);
    }

    static String add(String extension, String id, long now, long expires) {
        var data = read(extension);
        var revoked = markers(data);
        if (revoked.containsKey(id)) return extension;
        revoked.entrySet().removeIf(entry -> ((Number) entry.getValue()).longValue() <= now);
        revoked.put(id, expires);
        data.put(KEY, revoked);
        String next = JSON.toJSONString(data, JSONWriter.Feature.WriteNulls);
        if (next.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            // Never evict a still-live marker or silently report a successful logout.
            throw new IllegalStateException("Session state capacity exceeded");
        }
        return next;
    }

    private static JSONObject read(String extension) {
        if (extension == null || extension.isBlank()) return new JSONObject();
        if (JSON.isValidObject(extension)) return JSON.parseObject(extension);
        if (extension.contains(KEY)) throw new IllegalStateException("Invalid session state");
        // Older installations may have a plain-text extension. Retain it verbatim,
        // without turning an existing user into an account that cannot authenticate.
        var wrapped = new JSONObject();
        wrapped.put("legacyExtend", extension);
        return wrapped;
    }

    private static JSONObject markers(JSONObject data) {
        if (!data.containsKey(KEY)) return new JSONObject();
        if (data.get(KEY) instanceof JSONObject map && map.values().stream()
            .allMatch(value -> value instanceof Long || value instanceof Integer)) return map;
        throw new IllegalStateException("Invalid session state");
    }
}
