package io.github.lunasaw.voglander.web.api.business.runtime;

import static io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager.Definition.PYTHON_PLUGIN_MANAGEMENT_ENABLED;

import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;

import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Governs registry management only. The original launch flag still independently gates intake/validation. */
@Service
public class PythonPluginManagementSettings {
    private final RuntimeSettingsManager runtime;
    private final boolean launchDefault;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);

    public PythonPluginManagementSettings(RuntimeSettingsManager runtime,
            @Value("${voglander.vision-plugins.enabled:false}") boolean launchDefault) {
        this.runtime = runtime;
        this.launchDefault = launchDefault;
    }

    public RuntimeSettingsController.Item read() {
        try {
            return runtime.read(PYTHON_PLUGIN_MANAGEMENT_ENABLED).map(PythonPluginManagementSettings::saved)
                .orElseGet(() -> new RuntimeSettingsController.Item(
                    PYTHON_PLUGIN_MANAGEMENT_ENABLED.id(), "BOOLEAN", launchDefault, 0, "DEFAULT", null));
        } catch (DataAccessException | IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "插件管理设置暂不可读");
        }
    }

    RuntimeSettingsController.Item update(boolean enabled, long expectedVersion) {
        lock.writeLock().lock();
        try {
            var previous = read();
            if (previous.version() != expectedVersion) throw conflict();
            if (previous.version() > 0 && previous.value() == enabled) return previous;
            return runtime.compareAndSet(PYTHON_PLUGIN_MANAGEMENT_ENABLED, enabled, expectedVersion)
                .map(PythonPluginManagementSettings::saved).orElseThrow(PythonPluginManagementSettings::conflict);
        } catch (DataAccessException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "插件管理设置未能保存");
        } finally {
            lock.writeLock().unlock();
        }
    }

    public <T> T whileEnabled(Supplier<T> work) {
        lock.readLock().lock();
        try {
            if (!read().value()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Python 插件管理已关闭");
            return work.get();
        } finally {
            lock.readLock().unlock();
        }
    }

    private static RuntimeSettingsController.Item saved(RuntimeSettingsManager.Value value) {
        return new RuntimeSettingsController.Item(PYTHON_PLUGIN_MANAGEMENT_ENABLED.id(),
            "BOOLEAN", value.enabled(), value.version(), "DATABASE", value.updatedAt());
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "运行设置已变更，请刷新");
    }
}
