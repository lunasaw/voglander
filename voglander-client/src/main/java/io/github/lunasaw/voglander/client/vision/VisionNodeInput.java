package io.github.lunasaw.voglander.client.vision;

import java.util.Map;

/** Internal node envelope kept separate from LiteFlow and plugin implementation types. */
public record VisionNodeInput(Map<String, Object> values, Map<String, Object> config) {
    public VisionNodeInput {
        values = values == null ? Map.of() : Map.copyOf(values);
        config = config == null ? Map.of() : Map.copyOf(config);
    }
    public static VisionNodeInput empty() { return new VisionNodeInput(Map.of(), Map.of()); }
}
