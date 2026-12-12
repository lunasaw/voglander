package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.lang.reflect.Proxy;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import io.github.lunasaw.voglander.web.api.business.runtime.RuntimeSettingsStore;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class VisionPluginManagementCapabilityControllerTest {
    private static final String API = "/api/v1/vision/plugin-management/capabilities";

    @Test
    void absentPropertyStillRegistersTheReadOnlyControllerAndDoesNotEnableAnything() {
        context().run(app -> verify(app.getBean(VisionPluginManagementCapabilityController.class), false));
    }

    @Test
    void configuredButMissingExactGetHandlerRemainsClosed() {
        context().withPropertyValues("voglander.vision-plugins.enabled=true")
            .withUserConfiguration(MappedWritesOnly.class)
            .run(app -> verify(app.getBean(VisionPluginManagementCapabilityController.class), false));
    }

    @Test
    void registeredGetHandlerNeverBypassesTheFlagOrClaimsWorkerReadiness() {
        var mapped = context().withUserConfiguration(MappedRegistryRead.class);
        mapped.run(app -> verify(app.getBean(VisionPluginManagementCapabilityController.class), false));
        mapped.withPropertyValues("voglander.vision-plugins.enabled=true")
            .run(app -> verify(app.getBean(VisionPluginManagementCapabilityController.class), true));
    }

    @Test
    void reportsInstalledDemoRegardlessOfPythonSwitchOrWorkerReadiness() {
        context().withUserConfiguration(MappedWritesOnly.class, DemoWorkspace.class)
            .run(app -> {
                var mvc = standaloneSetup(app.getBean(VisionPluginManagementCapabilityController.class)).build();
                mvc.perform(get(API).header("Authorization", "Bearer synthetic-admin"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.syntheticVisionEnabled").value(true))
                    .andExpect(jsonPath("$.enabled").value(false))
                    .andExpect(jsonPath("$.runtimeAvailable").value(false));
            });
    }

    @Profile("plugin-capability-fixtures")
    @RestController
    static class DemoWorkspace {
        @GetMapping("/api/v1/synthetic-vision/workspace") String read() { return "fixture"; }
    }

    private ApplicationContextRunner context() {
        // Keep mock routes out of the full application component scan.
        return new ApplicationContextRunner()
            .withInitializer(app -> app.getEnvironment().addActiveProfile("plugin-capability-fixtures"))
            .withUserConfiguration(CapabilityOnly.class)
            .withBean(RuntimeSettingsStore.class, () -> org.mockito.Mockito.mock(RuntimeSettingsStore.class))
            .withBean(AuthService.class, () -> (AuthService) Proxy.newProxyInstance(
                AuthService.class.getClassLoader(), new Class<?>[]{AuthService.class}, (proxy, method, args) -> {
                    if (!"getUserByToken".equals(method.getName())) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    return switch ((String) args[0]) {
                        case "synthetic-admin" -> user(1L, 1);
                        case "synthetic-peer" -> user(2L, 1);
                        case "synthetic-revoked" -> user(1L, 0);
                        default -> null;
                    };
                }));
    }

    private static UserDTO user(long id, int status) {
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(status);
        return user;
    }

    private static void verify(VisionPluginManagementCapabilityController controller, boolean expected) throws Exception {
        var mvc = standaloneSetup(controller).build();
        mvc.perform(get(API)).andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.enabled").doesNotExist());
        for (String denied : new String[]{"synthetic-peer", "synthetic-revoked", "synthetic-invalid"}) {
            mvc.perform(get(API).header("Authorization", "Bearer " + denied))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.enabled").doesNotExist());
        }
        for (String route : new String[]{API, "/v1/vision/plugin-management/capabilities"}) {
            mvc.perform(get(route).header("Authorization", "Bearer synthetic-admin"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.enabled").value(expected))
                .andExpect(jsonPath("$.runtimeAvailable").value(false))
                .andExpect(jsonPath("$.syntheticVisionEnabled").value(false));
        }
        mvc.perform(post(API).header("Authorization", "Bearer synthetic-admin")).andExpect(status().isMethodNotAllowed());
    }

    @Import({VisionPluginManagementCapabilityController.class, PythonPluginManagementSettings.class})
    static class CapabilityOnly {}

    static class MappedWritesOnly {
        @Bean RequestMappingHandlerMapping requestMappingHandlerMapping() { return new RequestMappingHandlerMapping(); }
        @Bean WritesOnly writesOnly() { return new WritesOnly(); }
    }

    @Import(MappedWritesOnly.class)
    static class MappedRegistryRead {
        @Bean RegistryRead registryRead() { return new RegistryRead(); }
    }

    @Profile("plugin-capability-fixtures")
    @RestController
    static class WritesOnly {
        @PostMapping("/api/v1/vision/plugin-versions") String write() { return "fixture"; }
        @GetMapping("/api/v1/vision/plugin-versions/{id}") String details() { return "fixture"; }
    }

    @Profile("plugin-capability-fixtures")
    @RestController
    static class RegistryRead {
        @GetMapping("/api/v1/vision/plugin-versions") String read() { return "fixture"; }
    }
}
