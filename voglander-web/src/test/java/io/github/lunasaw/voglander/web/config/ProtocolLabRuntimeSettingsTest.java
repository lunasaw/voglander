package io.github.lunasaw.voglander.web.config;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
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
    private ProtocolLabRuntimeSettings settings(boolean available) {
        var beans = new StaticListableBeanFactory();
        AuthService auth = (AuthService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{AuthService.class}, (p, m, args) -> {
            if (!"getUserByToken".equals(m.getName())) throw new UnsupportedOperationException(m.getName());
            var user = new UserDTO();
            user.setId("admin".equals(args[0]) ? 1L : 2L);
            user.setStatus(1);
            return user;
        });
        return new ProtocolLabRuntimeSettings(auth, beans.getBeanProvider(LabMediaPushService.class),
            beans.getBeanProvider(LabKeepaliveScheduler.class), beans.getBeanProvider(LabSipClient.class), available, home.toString());
    }
}
