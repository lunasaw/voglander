package io.github.lunasaw.voglander.web.api.vision.plugin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.Optional;

import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowEnvironment.Management;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.env.MockEnvironment;

class PluginFlowSettingsTest {
    @Test
    void launchTransportAndSavedManagementAreIndependent() {
        var config = new MockEnvironment();
        var beans = new DefaultListableBeanFactory();
        var store = mock(RuntimeSettingsManager.class);
        var settings = new PluginFlowSettings(config, new PythonPluginManagementSettings(store, false),
            beans.getBeanProvider(VisionPluginRegistry.class), beans.getBeanProvider(PythonWorkerTransport.class),
            beans.getBeanProvider(PythonRuntimeSupervisor.class));
        assertFalse(settings.runtime());
        config.setProperty("voglander.vision-runtime.enabled", "true");
        assertFalse(settings.runtime());
        config.setProperty("voglander.task.runtime-enabled", "true");
        assertTrue(settings.runtime());
        config.setProperty("voglander.task.enabled", "false");
        assertFalse(settings.runtime());
        config.setProperty("voglander.task.enabled", "true");
        config.setProperty("voglander.vision-runtime.python.enabled", "true");
        assertFalse(settings.python());
        beans.registerSingleton("transport", mock(PythonWorkerTransport.class));
        beans.registerSingleton("supervisor", mock(PythonRuntimeSupervisor.class));
        assertTrue(settings.python());
        assertEquals(Management.DISABLED, settings.management());
        assertTrue(settings.registered().isEmpty());
        when(store.read(RuntimeSettingsManager.Definition.PYTHON_PLUGIN_MANAGEMENT_ENABLED))
            .thenReturn(Optional.of(new RuntimeSettingsManager.Value(true, 1, Instant.EPOCH)))
            .thenThrow(new DataAccessResourceFailureException("storage unavailable"));
        assertEquals(Management.ENABLED, settings.management());
        assertEquals(Management.UNAVAILABLE, settings.management());
        assertTrue(settings.registered().isEmpty());
        assertTrue(settings.runtime());
        verify(store, never()).compareAndSet(any(), anyBoolean(), anyLong());
    }
}
