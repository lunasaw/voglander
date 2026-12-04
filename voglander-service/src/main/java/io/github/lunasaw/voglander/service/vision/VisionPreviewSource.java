package io.github.lunasaw.voglander.service.vision;

import java.util.Set;
import com.alibaba.fastjson2.JSONObject;

/** Only the live fixture unit that produced an authorized committed event can be previewed. */
final class VisionPreviewSource {
    private static final Set<String> LIVE = Set.of("SINGLE_LIVE", "CONTINUOUS_LIVE");
    private VisionPreviewSource() {}

    static String match(JSONObject event, JSONObject batch) {
        var summary = batch.getJSONObject("summary");
        if (summary == null || !LIVE.contains(summary.getString("template"))) return null;
        for (Object value : batch.getJSONArray("results")) {
            var row = (JSONObject) value;
            var unit = row.getString("unitId");
            if ("HIT".equals(row.getString("verdict")) && event.getString("deviceId").equals(row.getString("deviceId"))
                && event.getString("channelId").equals(row.getString("channelId"))
                && unit != null && unit.matches("task_fixture_[a-f0-9]{32}")) return unit;
        }
        return null;
    }
}
