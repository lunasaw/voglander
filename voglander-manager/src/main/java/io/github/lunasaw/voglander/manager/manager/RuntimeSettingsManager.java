package io.github.lunasaw.voglander.manager.manager;

import java.time.Instant;
import java.util.Optional;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore;

/** Only the two site-wide switches may be read or changed through this entry point. */
@Component
public class RuntimeSettingsManager {
    public enum Definition {
        PROTOCOL_LAB_ENABLED(RuntimeSettingsStore.Definition.PROTOCOL_LAB_ENABLED),
        PYTHON_PLUGIN_MANAGEMENT_ENABLED(RuntimeSettingsStore.Definition.PYTHON_PLUGIN_MANAGEMENT_ENABLED);

        private final RuntimeSettingsStore.Definition key;

        Definition(RuntimeSettingsStore.Definition key) {
            this.key = key;
        }

        public String id() {
            return key.id();
        }
    }

    private final RuntimeSettingsStore store;

    public RuntimeSettingsManager(RuntimeSettingsStore store) {
        this.store = store;
    }

    public record Value(boolean enabled, long version, Instant updatedAt) {}

    public Optional<Value> read(Definition definition) {
        return store.read(definition.key).map(RuntimeSettingsManager::toValue);
    }

    public Optional<Value> compareAndSet(Definition definition, boolean enabled, long expectedVersion) {
        return store.compareAndSet(definition.key, enabled, expectedVersion).map(RuntimeSettingsManager::toValue);
    }

    private static Value toValue(RuntimeSettingsStore.Value value) {
        return new Value(value.enabled(), value.version(), value.updatedAt());
    }
}
