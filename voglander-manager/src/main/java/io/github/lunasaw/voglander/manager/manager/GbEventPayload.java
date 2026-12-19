package io.github.lunasaw.voglander.manager.manager;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Whitelist the SDK 1.8.10 payload. Never persist arbitrary XML text, session or storage identifiers. */
final class GbEventPayload {
    private GbEventPayload() {}

    static Map<String, Object> project(String type, Map<String, Object> payload) {
        var out = new LinkedHashMap<String, Object>();
        switch (type) {
            case "Response.SdCardStatus" -> out.put("items", rows(payload, "sdCardStatusInfo", "items",
                "id", "formatProgress", "capacity", "freeSpace"));
            case "Response.HomePosition" -> {
                var position = object(payload.get("homePosition"));
                numbers(position, out, "enabled", "resetTime", "presetIndex");
                if (!out.containsKey("enabled") || (int) out.get("enabled") > 1) throw invalid();
            }
            case "Response.CruiseTrackList" -> out.put("tracks", rows(payload, "cruiseTrackList", "tracks", "number"));
            case "Response.CruiseTrack" -> {
                numbers(payload, out, "number");
                if (out.isEmpty()) throw invalid();
                out.put("points", rows(payload, "cruisePointList", "points", "presetIndex", "stayTime", "speed"));
            }
            case "Notify.UpgradeResult" -> {
                if (!(payload.get("upgradeResult") instanceof String result)
                    || !result.matches("(?i)OK|ERROR|FAIL|FAILED|SUCCESS|[0-9]{1,3}")) throw invalid();
                out.put("upgradeResult", result);
            }
            case "Notify.SnapShotFinished" -> {
                if (!(payload.get("snapShotFileIds") instanceof List<?> files)
                    || files.stream().anyMatch(id -> !(id instanceof String value) || value.isBlank())) throw invalid();
                out.put("fileCount", files.size());
            }
            case "Notify.VideoUpload" -> {
                if (!(payload.get("time") instanceof String time)) throw invalid();
                try {
                    LocalDateTime.parse(time);
                } catch (DateTimeParseException ignored) {
                    throw invalid();
                }
                out.put("time", time);
            }
            default -> throw invalid();
        }
        return out;
    }

    private static List<Map<String, Object>> rows(Map<String, Object> payload, String section, String key,
                                                  String... fields) {
        var parent = object(payload.get(section));
        if (!(parent.get(key) instanceof List<?> list)
            || (parent.containsKey("num") && !Integer.valueOf(list.size()).equals(parent.get("num")))) throw invalid();
        var result = new ArrayList<Map<String, Object>>();
        for (Object item : list) {
            var source = object(item);
            var row = new LinkedHashMap<String, Object>();
            numbers(source, row, fields);
            if (key.equals("items")) {
                if (!(source.get("status") instanceof String status)
                    || !status.matches("(?i)NORMAL|ABNORMAL|ON|OFF|OK|ERROR|FULL|UNFORMATTED|[0-9]{1,3}")) throw invalid();
                row.put("status", status);
            }
            if (!row.containsKey(fields[0])) throw invalid();
            result.add(row);
        }
        return result;
    }

    private static Map<?, ?> object(Object raw) {
        if (raw instanceof Map<?, ?> value) return value;
        throw invalid();
    }

    private static void numbers(Map<?, ?> source, Map<String, Object> target, String... keys) {
        for (String key : keys) {
            if (!source.containsKey(key)) continue;
            if (!(source.get(key) instanceof Integer value) || value < 0) throw invalid();
            target.put(key, value);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid GB28181 event fields");
    }
}
