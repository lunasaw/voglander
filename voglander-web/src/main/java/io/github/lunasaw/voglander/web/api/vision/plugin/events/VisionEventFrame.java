package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader;

/** Only the five public summary fields are part of the SSE data line, in this order. */
final class VisionEventFrame {
    private VisionEventFrame() {
    }

    static String encode(VisionPluginEventReader.Summary event) {
        var data = new JSONObject(5);
        data.put("cursor", event.cursor());
        data.put("eventId", event.eventId());
        data.put("executionId", event.executionId());
        data.put("detectionType", event.detectionType());
        data.put("acceptedAtMs", event.acceptedAtMs());
        return legacyEscapes(JSON.toJSONString(data, JSONWriter.Feature.WriteNulls));
    }

    // Preserve uppercase hex for control characters. Skip escaped backslashes so that
    // literal text resembling an escape sequence is never rewritten.
    private static String legacyEscapes(String json) {
        StringBuilder result = null;
        for (int i = json.indexOf('\\'); i >= 0; i = json.indexOf('\\', i + 2)) {
            if (json.startsWith("\\u00", i) && i + 5 < json.length() && json.charAt(i + 4) <= '1') {
                char digit = json.charAt(i + 5);
                if (digit >= 'a' && digit <= 'f') {
                    if (result == null) result = new StringBuilder(json);
                    result.setCharAt(i + 5, Character.toUpperCase(digit));
                }
            }
        }
        return result == null ? json : result.toString();
    }
}
