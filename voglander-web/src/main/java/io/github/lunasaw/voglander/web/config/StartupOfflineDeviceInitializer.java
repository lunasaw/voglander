package io.github.lunasaw.voglander.web.config;

import static io.github.lunasaw.voglander.web.config.StartupOfflineDeviceExamples.*;

import io.github.lunasaw.voglander.manager.manager.StartupOfflineDeviceManager;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** One-time startup inventory seed, after dialect-specific schema initialization. No transport calls. */
@Component
@ConditionalOnProperty(name = "voglander.bootstrap.offline-device-examples", havingValue = "true")
public class StartupOfflineDeviceInitializer {
    private final StartupOfflineDeviceManager manager;

    public StartupOfflineDeviceInitializer(StartupOfflineDeviceManager manager) {
        this.manager = manager;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        manager.seed(GB.stream().map(StartupOfflineDeviceInitializer::example).toList(),
            ONVIF.stream().map(StartupOfflineDeviceInitializer::example).toList(), NO_NETWORK_IP, NO_SERVER,
            (id, metadata) -> !readHistory(id, metadata).isEmpty());
    }

    private static StartupOfflineDeviceManager.Example example(Example row) {
        return new StartupOfflineDeviceManager.Example(row.deviceId(), row.registryId(), row.address(),
            row.channelId(), row.name(), Instant.parse(row.history().get(0).at()), row.seenAt(),
            row.metadata(), row.longitude(), row.latitude(), row.positionMetadata());
    }
}
