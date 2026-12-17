package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.lang.reflect.Proxy;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import io.github.lunasaw.voglander.manager.manager.VisionPluginVersionManager;
import io.github.lunasaw.voglander.repository.vision.VisionPluginVersionStore;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class VisionPluginRegistryControllerTest {
    private static final String API = "/api/v1/vision/plugin-versions";
    @TempDir Path home;

    @Test void defaultFlagWiresRegistryButDoesNotEnableManagement() {
        new ApplicationContextRunner().withUserConfiguration(RegistryBeans.class)
            .withBean(AuthService.class, () -> org.mockito.Mockito.mock(AuthService.class))
            .withBean(JdbcTemplate.class, () -> org.mockito.Mockito.mock(JdbcTemplate.class))
            .withBean(RuntimeSettingsManager.class, () -> org.mockito.Mockito.mock(RuntimeSettingsManager.class))
            .run(context -> {
                org.junit.jupiter.api.Assertions.assertNull(context.getStartupFailure());
                assertTrue(context.getBeansOfType(VisionPluginRegistryController.class).size() == 1);
                assertTrue(context.getBeansOfType(VisionPluginRegistry.class).size() == 1);
                assertTrue(context.getBeansOfType(VisionPluginStore.class).size() == 1);
                assertFalse(context.getBean(PythonPluginManagementSettings.class).read().value());
            });
    }

    @Configuration(proxyBeanMethods=false)
    @Import({VisionPluginRegistryController.class, VisionPluginRegistry.class, VisionPluginStore.class,
        VisionPluginVersionManager.class, VisionPluginVersionStore.class,
        PythonPluginManagementSettings.class})
    static class RegistryBeans {}

    @Test void adminsReadAndImportButNoEndpointCanInjectTrustedReports() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + home.resolve("registry-api.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.25-vision-plugin-registry.sql")).execute(source);
        var digest = "a".repeat(64);
        var store = new VisionPluginStore(new VisionPluginVersionManager(
            new VisionPluginVersionStore(new JdbcTemplate(source))));
        var registry = new VisionPluginRegistry(store,(site,ref) -> new VisionPluginRegistry.ImportReceipt(site,
            "com.example.detector","1.0.0",digest,"b".repeat(64),List.of("linux-64-cpu")),null,"site-a");
        AuthService auth = (AuthService) Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{AuthService.class},(p,m,args) -> {
            if (!"getUserByToken".equals(m.getName())) throw new UnsupportedOperationException(m.getName());
            var user = new UserDTO();
            user.setStatus(1);
            user.setId("admin".equals(args[0]) ? 1L : 2L);
            return user;
        });
        var mvc = standaloneSetup(new VisionPluginRegistryController(auth,registry,
            new PythonPluginManagementSettings(org.mockito.Mockito.mock(RuntimeSettingsManager.class),true))).build();
        String body = "{\"uploadRef\":\"upload-1\",\"zipSha256\":\"" + digest + "\"}";
        mvc.perform(get(API)).andExpect(status().isForbidden());
        mvc.perform(get(API).header("Authorization","Bearer viewer")).andExpect(status().isForbidden());
        mvc.perform(post(API).header("Authorization","Bearer admin").contentType("application/json").content(body))
            .andExpect(status().isBadRequest());
        mvc.perform(post(API).header("Authorization","Bearer admin").header("Idempotency-Key","key-1")
            .contentType("application/json").content(body)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control","no-store"))
            .andExpect(jsonPath("$.data.state").value("UPLOADED"));
        mvc.perform(get("/v1/vision/plugin-versions").header("Authorization","Bearer admin"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].pluginId").value("com.example.detector"));
        mvc.perform(post(API+"/com.example.detector/1.0.0/self-test").header("Authorization","Bearer admin")
            .contentType("application/json").content("{\"report\":\"fake\"}")).andExpect(status().isNotFound());
        mvc.perform(post(API+"/com.example.detector/1.0.0/publish").header("Authorization","Bearer admin")
            .contentType("application/json").content("{\"expectedRevision\":0}")).andExpect(status().isConflict());
    }
}
