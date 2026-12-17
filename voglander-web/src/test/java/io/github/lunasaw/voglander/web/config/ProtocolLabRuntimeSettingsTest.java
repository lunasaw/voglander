package io.github.lunasaw.voglander.web.config;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.nio.file.Files;
import org.sqlite.SQLiteDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabKeepaliveScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolLabRuntimeSettingsTest {
    @TempDir Path home;
    @Test void defaultOnAndOperatorChoiceSurvivesNewInstance() {
        var first = settings(true);
        assertTrue(first.active());
        first.update("Bearer admin", new ProtocolLabRuntimeSettings.Setting(false));
        assertFalse(settings(true).active());
        settings(true).update("Bearer admin", new ProtocolLabRuntimeSettings.Setting(true));
        assertTrue(settings(true).active());
    }
    @Test void rejectsOperatorsAndCannotEnableAbsentRuntime() {
        var local = settings(true);
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class, () -> local.read("Bearer operator")).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class, () -> local.access(null)).getStatusCode());
        assertFalse(settings(false).active());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> settings(false).update("Bearer admin", new ProtocolLabRuntimeSettings.Setting(true))).getStatusCode());
    }
    @Test void legacyChoiceStaysReadOnlyAndVersionedWriteRehydrates() throws Exception {
        Path legacy = Files.createDirectories(home.resolve(".voglander")).resolve("protocol-lab-enabled");
        Files.writeString(legacy, "false");
        var first = settings(true);
        assertFalse(first.active());
        assertEquals("LEGACY", first.readRuntime("Bearer admin").source());
        var written = first.updateRuntime("Bearer admin", true, 0);
        assertEquals(1, written.version());
        assertEquals("DATABASE", written.source());
        assertNotNull(written.updatedAt());
        assertTrue(settings(true).active());
        assertEquals("false", Files.readString(legacy));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> settings(true).updateRuntime("Bearer admin", false, 0)).getStatusCode());
        assertEquals(2, settings(true).updateRuntime("Bearer admin", false, 1).version());
        assertFalse(settings(true).active());
    }
    private ProtocolLabRuntimeSettings settings(boolean available) {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + home.resolve("settings.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql")).execute(source);
        var store = new RuntimeSettingsManager(new RuntimeSettingsStore(new JdbcTemplate(source)));
        var beans = new StaticListableBeanFactory();
        AuthService auth = (AuthService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{AuthService.class}, (p, m, args) -> {
            if (!"getUserByToken".equals(m.getName())) throw new UnsupportedOperationException(m.getName());
            var user = new UserDTO();
            user.setId("admin".equals(args[0]) ? 1L : 2L);
            user.setStatus(1);
            return user;
        });
        return new ProtocolLabRuntimeSettings(auth, beans.getBeanProvider(LabMediaPushService.class),
            beans.getBeanProvider(LabKeepaliveScheduler.class), beans.getBeanProvider(LabSipClient.class), available, home.toString(), store);
    }
}
