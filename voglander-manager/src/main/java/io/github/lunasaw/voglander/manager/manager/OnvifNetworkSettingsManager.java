package io.github.lunasaw.voglander.manager.manager;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.repository.onvif.OnvifNetworkSettingsStore;

@Component
public class OnvifNetworkSettingsManager {
    private final OnvifNetworkSettingsStore store;

    public OnvifNetworkSettingsManager(OnvifNetworkSettingsStore store) {
        this.store = store;
    }

    public record Revision(List<String> ranges, boolean discovery, long version, Instant updatedAt) {}

    public Optional<Revision> read() {
        try {
            return store.read().map(OnvifNetworkSettingsManager::toRevision);
        } catch (DataAccessException e) {
            throw new StorageUnavailable(e);
        }
    }

    public Revision save(List<String> ranges, boolean discovery, long expectedVersion) {
        try {
            return store.save(ranges, discovery, expectedVersion)
                .map(OnvifNetworkSettingsManager::toRevision)
                .orElseThrow(RevisionConflict::new);
        } catch (DataAccessException e) {
            throw new StorageUnavailable(e);
        }
    }

    private static Revision toRevision(OnvifNetworkSettingsStore.Value value) {
        return new Revision(value.ranges(), value.discovery(), value.version(), value.updatedAt());
    }

    public static class RevisionConflict extends RuntimeException {}

    public static class StorageUnavailable extends RuntimeException {
        private StorageUnavailable(Throwable cause) {
            super(cause);
        }
    }
}
