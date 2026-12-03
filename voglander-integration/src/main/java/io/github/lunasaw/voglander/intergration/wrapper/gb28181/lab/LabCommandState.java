package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import java.util.HashMap;
import java.util.Map;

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
