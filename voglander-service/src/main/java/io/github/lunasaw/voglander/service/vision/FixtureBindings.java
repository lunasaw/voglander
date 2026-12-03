package io.github.lunasaw.voglander.service.vision;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

/** Site-admin deployment allowlist, not editable via the task API. */
public final class FixtureBindings {
    private final Map<String, Camera> bindings;

    private FixtureBindings(Map<String, Camera> bindings) {
        this.bindings = Map.copyOf(bindings);
    }

    public record Source(String alias, String unitId) {}
    public record Camera(String device, String channel) {}

    public static FixtureBindings parse(String configured) {
        var entries = new HashMap<String, Camera>();
        var channels = new HashSet<Camera>();
        for (String entry : configured.split(",")) {
            if (entry.isBlank()) continue;
            String[] fields = entry.strip().split("[=:]", -1);
            if (fields.length != 3 || !fields[0].matches("[a-z][a-z0-9_-]{0,39}")
                || !fields[1].matches("[0-9]{20}") || !fields[2].matches("[0-9]{20}")) {
                throw new IllegalArgumentException("Invalid fixture registration binding");
            }
            var camera = new Camera(fields[1], fields[2]);
            if (!channels.add(camera) || entries.putIfAbsent(fields[0], camera) != null) {
                throw new IllegalArgumentException("Duplicate fixture registration binding");
            }
        }
        return new FixtureBindings(entries);
    }

    public List<Camera> cameras() {
        return bindings.values().stream().sorted(java.util.Comparator.comparing(Camera::channel)).toList();
    }

    public List<VisionTaskInput.Work> allowed(List<Source> sources, BiPredicate<String, String> registered) {
        return sources.stream().flatMap(source -> {
            Camera binding = bindings.get(source.alias());
            if (binding == null || !registered.test(binding.device(), binding.channel())) {
                return java.util.stream.Stream.empty();
            }
            return java.util.stream.Stream.of(new VisionTaskInput.Work(source.unitId(), binding.device(), binding.channel()));
        }).toList();
    }
}
