package io.github.lunasaw.voglander.web.api.vision.plugin;

import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowEnvironment;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
class PluginFlowSettings implements PluginFlowEnvironment {
    private final Environment config;
    private final PythonPluginManagementSettings settings;
    private final ObjectProvider<VisionPluginRegistry> registry;
    private final ObjectProvider<PythonWorkerTransport> transport;
    private final ObjectProvider<PythonRuntimeSupervisor> supervisor;

    @Override public boolean runtime() {
        return config.getProperty("voglander.vision-runtime.enabled", Boolean.class, false)
            && config.getProperty("voglander.task.runtime-enabled", Boolean.class, false)
            && config.getProperty("voglander.task.enabled", Boolean.class, true);
    }

    @Override public boolean python() {
        return config.getProperty("voglander.vision-runtime.python.enabled", Boolean.class, false)
            && transport.getIfUnique() != null && supervisor.getIfUnique() != null;
    }

    @Override public Management management() {
        try {
            return settings.read().value() ? Management.ENABLED : Management.DISABLED;
        } catch (ResponseStatusException unavailable) {
            // Fail closed for Python without disabling the independent capture/metric chains.
            return Management.UNAVAILABLE;
        }
    }

    @Override public List<Version> registered() {
        try {
            return settings.whileEnabled(() -> registry.getObject().list().stream()
                .filter(item -> "PUBLISHED".equals(item.state()))
                .map(item -> new Version(item.pluginId(), item.version())).toList());
        } catch (ResponseStatusException unavailable) {
            return List.of();
        }
    }
}
