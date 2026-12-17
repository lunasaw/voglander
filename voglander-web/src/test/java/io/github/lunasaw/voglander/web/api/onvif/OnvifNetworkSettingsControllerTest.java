package io.github.lunasaw.voglander.web.api.onvif;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteDataSource;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.OnvifNetworkSettingsManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.onvif.OnvifNetworkSettingsStore;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class OnvifNetworkSettingsControllerTest {
    private static final String API = "/business-settings/onvif-network";
    @TempDir Path home;

    @Test void enforcesAdminBeforeDisclosureAndReturnsActualStatuses() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + home.resolve("settings.db"));
        var jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.24-onvif-network-settings.sql")).execute(source);
        AuthService auth = (AuthService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{AuthService.class}, (p,m,a) -> {
            if (!"getUserByToken".equals(m.getName())) throw new UnsupportedOperationException(m.getName());
            var user = new UserDTO();
            user.setId("admin".equals(a[0]) ? 1L : 2L);
            user.setStatus(1);
            return user;
        });
        var manager = new OnvifNetworkSettingsManager(new OnvifNetworkSettingsStore(jdbc));
        var settings = new OnvifNetworkSettings(manager, "", false);
        var mvc = standaloneSetup(new OnvifNetworkSettingsController(auth, settings)).build();
        String change = """
            {"allowedSubnets":["192.168.44.0/24"],"discoveryEnabled":true,"expectedVersion":0}
            """;
        mvc.perform(get(API)).andExpect(status().isForbidden());
        mvc.perform(put(API).header("Authorization","Bearer viewer").contentType("application/json").content(change))
            .andExpect(status().isForbidden());
        mvc.perform(get(API).header("Authorization","Bearer admin")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control","no-store"))
            .andExpect(jsonPath("$.data.discoveryEnabled").value(false))
            .andExpect(jsonPath("$.data.allowedSubnets").isEmpty());
        mvc.perform(put(API).header("Authorization","Bearer admin").contentType("application/json").content(change))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1))
            .andExpect(jsonPath("$.data.updatedAt").isString());
        mvc.perform(put(API).header("Authorization","Bearer admin").contentType("application/json").content(change))
            .andExpect(status().isConflict());
        mvc.perform(put(API).header("Authorization","Bearer admin").contentType("application/json")
            .content(change.replace("192.168.44.0/24","169.254.169.254/32")))
            .andExpect(status().isBadRequest());
        jdbc.execute("DROP TABLE tb_onvif_network_setting");
        mvc.perform(get(API).header("Authorization","Bearer admin")).andExpect(status().isServiceUnavailable());
    }
}
