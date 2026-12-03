package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.List;
import io.github.lunasaw.gb28181.common.entity.control.instruction.enums.PresetControlEnum;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * In-memory state of the built-in, single synthetic GB28181 device.
 * Updates are only made by device-side SIP callbacks, never by the platform REST command sender.
 */
@Component
@ConditionalOnProperty(name = "voglander.protocol-lab.enabled", havingValue = "true")
public class LabCommandState {

    private final Map<String, Map<String, Object>> commands = new HashMap<>();
    private long sequence;
    private final Map<String, TreeSet<Integer>> presetLists = new HashMap<>();
    private final Map<String, Integer> activePresets = new HashMap<>();

    public synchronized Map<String, Object> applyPreset(String channel, PresetControlEnum operation, int id,
        Map<String, Object> received) {
        TreeSet<Integer> presets = presetLists.computeIfAbsent(channel, ignored -> new TreeSet<>());
        boolean applied = switch (operation) {
            case SET_PRESET -> { presets.add(id); yield true; }
            case CALL_PRESET -> {
                if (!presets.contains(id)) yield false;
                activePresets.put(channel, id);
                yield true;
            }
            case DELETE_PRESET -> {
                boolean existed = presets.remove(id);
                activePresets.remove(channel, id);
                yield existed;
            }
        };
        Map<String, Object> entry = new HashMap<>(received);
        entry.put("action", switch (operation) {
            case SET_PRESET -> "SET";
            case CALL_PRESET -> "GOTO";
            case DELETE_PRESET -> "DEL";
        });
        entry.put("presetId", id);
        entry.put("applied", applied);
        entry.put("presetIds", List.copyOf(presets));
        entry.put("activePreset", activePresets.getOrDefault(channel, 0));
        return record("preset", entry);
    }

    public synchronized Map<String, Object> record(String kind, Map<String, Object> details) {
        Map<String, Object> entry = new HashMap<>(details);
        entry.put("sequence", ++sequence);
        Map<String, Object> result = Map.copyOf(entry);
        commands.put(kind, result);
        return result;
    }

    public synchronized Map<String, Map<String, Object>> snapshot() {
        return Map.copyOf(commands);
    }
}
