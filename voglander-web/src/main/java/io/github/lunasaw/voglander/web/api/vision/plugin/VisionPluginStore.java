package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.manager.manager.VisionPluginVersionManager;
import io.github.lunasaw.voglander.manager.manager.VisionPluginVersionManager.Version;

/** Keeps the registry's lifecycle and HTTP projections independent of the persistence model. */
@Component
public class VisionPluginStore {
    private final VisionPluginVersionManager manager;

    public VisionPluginStore(VisionPluginVersionManager manager) {
        this.manager = manager;
    }

    record Row(String site, String pluginId, String version, String zipSha, String manifestSha, String profiles,
        String requestKey, String uploadRef, String state, long revision, long updatedAt, String evidenceSha, String imageSet) {
        VisionPluginRegistry.Item item() {
            return new VisionPluginRegistry.Item(pluginId, version, zipSha, manifestSha, List.of(profiles.split(",")),
                state, revision, Instant.ofEpochMilli(updatedAt));
        }

        Row updated(String next, long now, String report, String images) {
            return new Row(site, pluginId, version, zipSha, manifestSha, profiles, requestKey, uploadRef, next,
                revision + 1, now, report, images);
        }

        Version toVersion() {
            return new Version(site, pluginId, version, zipSha, manifestSha, profiles, requestKey, uploadRef,
                state, revision, updatedAt, evidenceSha, imageSet);
        }

        static Row from(Version value) {
            return new Row(value.site(), value.pluginId(), value.version(), value.zipSha(), value.manifestSha(),
                value.profiles(), value.requestKey(), value.uploadRef(), value.state(), value.revision(), value.updatedAt(),
                value.evidenceSha(), value.imageSet());
        }
    }

    void insert(Row row) {
        manager.insert(row.toVersion());
    }

    Row byRequest(String site, String requestKey) {
        return manager.byRequest(site, requestKey).map(Row::from).orElse(null);
    }

    Row find(String site, String pluginId, String version) {
        return manager.find(site, pluginId, version).map(Row::from).orElse(null);
    }

    List<Row> list(String site) {
        return manager.list(site).stream().map(Row::from).toList();
    }

    boolean transition(Row current, String next, long expected, long now, String report, String images) {
        return manager.transition(current.toVersion(), next, expected, now, report, images);
    }
}
