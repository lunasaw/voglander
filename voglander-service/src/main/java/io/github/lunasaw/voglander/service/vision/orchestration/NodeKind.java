package io.github.lunasaw.voglander.service.vision.orchestration;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Trusted node kinds available to the serial vision runtime. */
public enum NodeKind {
    ZLM_GET_SNAP("zlm.getSnap", "builtin.zlm.get-snap", "frame", null),
    IMAGE_ASSET_STORE("image.asset.store", "builtin.image.asset.store", "image", "frame"),
    YOLO_PERSON("yolo.person", "lunasaw.yolo-person", "result", "image"),
    PERSON_CONFIDENCE("person.confidence", "builtin.person.confidence", "result", "result"),
    EVENT_REPORTER("event.reporter", "builtin.event.reporter", null, "result"),
    IMAGE_BRIGHTNESS("image.brightness", "builtin.image.brightness", "metric", "image"),
    IMAGE_CONTRAST("image.contrast", "builtin.image.contrast", "metric", "image"),
    METRIC_THRESHOLD("metric.threshold", "builtin.metric.threshold", "metric", "metric"),
    METRIC_REPORTER("metric.reporter", "builtin.metric.reporter", null, "metric");

    private static final Map<String, NodeKind> ALIASES = Map.ofEntries(
        Map.entry("zlm.getsnap", ZLM_GET_SNAP),
        Map.entry("zlm.get-snap", ZLM_GET_SNAP),
        Map.entry("builtin.zlm.get-snap", ZLM_GET_SNAP),
        Map.entry("builtin.zlm.getsnap", ZLM_GET_SNAP),
        Map.entry("image.asset.store", IMAGE_ASSET_STORE),
        Map.entry("builtin.image.asset.store", IMAGE_ASSET_STORE),
        Map.entry("yolo.person", YOLO_PERSON),
        Map.entry("lunasaw.yolo-person", YOLO_PERSON),
        Map.entry("builtin.yolo.person", YOLO_PERSON),
        Map.entry("person.confidence", PERSON_CONFIDENCE),
        Map.entry("builtin.person.confidence", PERSON_CONFIDENCE),
        Map.entry("event.reporter", EVENT_REPORTER),
        Map.entry("builtin.event.reporter", EVENT_REPORTER)
    );

    private final String wireName;
    private final String defaultPluginId;
    private final String outputPort;
    private final String inputPort;

    NodeKind(String wireName, String defaultPluginId, String outputPort, String inputPort) {
        this.wireName = wireName;
        this.defaultPluginId = defaultPluginId;
        this.outputPort = outputPort;
        this.inputPort = inputPort;
    }

    public String wireName() { return wireName; }
    public String defaultPluginId() { return defaultPluginId; }
    public String outputPort() { return outputPort; }
    public String inputPort() { return inputPort; }

    public static Optional<NodeKind> resolve(String value) {
        for (NodeKind kind : values()) {
            if (kind.wireName.equals(value)) return Optional.of(kind);
        }
        return resolveLegacy(value);
    }

    // v1 falls back from an unknown kind to the plugin id. Do not expand that vocabulary.
    static Optional<NodeKind> resolveLegacy(String value) {
        if (value == null) return Optional.empty();
        return Optional.ofNullable(ALIASES.get(value.strip().toLowerCase(Locale.ROOT)));
    }
}
