package io.github.lunasaw.voglander.web.api.device.map;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class AmapRouteBusinessSettingsTest {
    @TempDir Path dir;

    @Test
    void routeCredentialIsIndependentEncryptedRotatableAndRemovable() throws Exception {
        String browserKey = "test_browser_key";
        String browserCode = "a".repeat(32);
        String routeKey = "b".repeat(32);
        String newRouteKey = "c".repeat(32);
        Path file = dir.resolve("amap-settings");
        var settings = new AmapBusinessSettings("", "", file.toString(), "test-only-encryption-key".repeat(2));
        settings.save(browserKey, browserCode);
        assertTrue(settings.routeServiceKey().isEmpty());
        assertThrows(ResponseStatusException.class, () -> settings.saveRouteServiceKey("not-a-route-key"));
        settings.saveRouteServiceKey(routeKey);
        assertEquals(routeKey, settings.routeServiceKey());
        assertFalse(Files.readString(dir.resolve("amap-settings.route")).contains(routeKey));
        assertEquals(browserKey, settings.current().webKey());
        assertEquals(browserCode, settings.current().securityCode());
        var reloaded = new AmapBusinessSettings("", "", file.toString(), "test-only-encryption-key".repeat(2));
        assertEquals(routeKey, reloaded.routeServiceKey());
        reloaded.saveRouteServiceKey(newRouteKey);
        assertEquals(newRouteKey, settings.routeServiceKey());
        reloaded.clearRouteServiceKey();
        assertTrue(settings.routeServiceKey().isEmpty());
        assertEquals(browserCode, settings.current().securityCode());
        assertFalse(new AmapBusinessSettingsController.RouteUpdate(routeKey).toString().contains(routeKey));
    }
}
