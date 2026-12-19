package io.github.lunasaw.voglander.service.live;

import java.util.LinkedHashMap;
import java.util.Map;

import lombok.Getter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "voglander.recording-archives.enabled", havingValue = "true")
@ConfigurationProperties(prefix = "voglander.recording-archives")
@Getter
public class RecordingArchiveProperties {
    private final Map<String, String> roots = new LinkedHashMap<>();
    private final Map<String, String> zones = new LinkedHashMap<>();
}
