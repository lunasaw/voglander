package io.github.lunasaw.voglander.manager.manager;

import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.repository.vision.VisionPluginVersionStore;

@Component
public class VisionPluginVersionManager {
    private final VisionPluginVersionStore store;

    public VisionPluginVersionManager(VisionPluginVersionStore store) {
        this.store = store;
    }

    public record Version(String site, String pluginId, String version, String zipSha, String manifestSha, String profiles,
        String requestKey, String uploadRef, String state, long revision, long updatedAt, String evidenceSha, String imageSet) {}

    /** Preserve insert failures so registration can resolve the winning request before looking up the version. */
    public void insert(Version version) {
        store.insert(toRow(version));
    }

    public Optional<Version> byRequest(String site, String requestKey) {
        return store.byRequest(site, requestKey).map(VisionPluginVersionManager::toVersion);
    }

    public Optional<Version> find(String site, String pluginId, String version) {
        return store.find(site, pluginId, version).map(VisionPluginVersionManager::toVersion);
    }

    public List<Version> list(String site) {
        return store.list(site).stream().map(VisionPluginVersionManager::toVersion).toList();
    }

    public boolean transition(Version current, String next, long expected, long now, String report, String images) {
        return store.transition(toRow(current), next, expected, now, report, images);
    }

    private static VisionPluginVersionStore.Row toRow(Version version) {
        return new VisionPluginVersionStore.Row(version.site(), version.pluginId(), version.version(), version.zipSha(),
            version.manifestSha(), version.profiles(), version.requestKey(), version.uploadRef(), version.state(),
            version.revision(), version.updatedAt(), version.evidenceSha(), version.imageSet());
    }

    private static Version toVersion(VisionPluginVersionStore.Row row) {
        return new Version(row.site(), row.pluginId(), row.version(), row.zipSha(), row.manifestSha(), row.profiles(),
            row.requestKey(), row.uploadRef(), row.state(), row.revision(), row.updatedAt(), row.evidenceSha(), row.imageSet());
    }
}
