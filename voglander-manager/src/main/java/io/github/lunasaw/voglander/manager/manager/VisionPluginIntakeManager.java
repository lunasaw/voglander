package io.github.lunasaw.voglander.manager.manager;

import java.time.Clock;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.repository.vision.VisionPluginIntakeStore;

@Component
@ConditionalOnProperty(prefix = "voglander.vision-plugins", name = {"enabled", "intake.enabled"}, havingValue = "true")
public class VisionPluginIntakeManager {
    private static final int MAX_SLOTS = 8;
    private final VisionPluginIntakeStore store;

    public VisionPluginIntakeManager(VisionPluginIntakeStore store) {
        this.store = store;
    }

    public record Intake(String ticket, String state, long compressedBytes, String zipSha256, Long acceptedUntilEpochMs,
        String manifest, String pluginId, String version, String profiles) {}

    public record Acceptance(String ticket, String zipSha256, String manifest, String pluginId, String version,
        String profiles, long validUntilEpochMs) {}

    /** Persist the reservation before any file is opened. An expired receipt still occupies its slot. */
    public boolean reserve(String site, String ticket, long length, Clock clock) {
        for (int slot = 1; slot <= MAX_SLOTS; slot++) {
            if (store.claim(site, slot, ticket, length, clock.millis())) return true;
        }
        return false;
    }

    public boolean quarantine(String site, String ticket, String sha) {
        return store.quarantine(site, ticket, sha);
    }

    public boolean accept(String site, Acceptance proof) {
        return store.accept(site, proof.ticket(), proof.zipSha256(), proof.manifest(), proof.pluginId(), proof.version(),
            proof.profiles(), proof.validUntilEpochMs());
    }

    public void abortReceiving(String site, String ticket) {
        store.abortReceiving(site, ticket);
    }

    public Optional<Intake> byTicket(String site, String ticket) {
        return store.byTicket(site, ticket).map(row -> new Intake(row.ticket(), row.state(), row.compressedBytes(),
            row.zipSha256(), row.acceptedUntilEpochMs(), row.manifest(), row.pluginId(), row.version(), row.profiles()));
    }
}
