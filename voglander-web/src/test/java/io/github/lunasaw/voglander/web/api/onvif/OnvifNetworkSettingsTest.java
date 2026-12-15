package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.manager.manager.OnvifNetworkSettingsManager;
import io.github.lunasaw.voglander.repository.onvif.OnvifNetworkSettingsStore;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.server.ResponseStatusException;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class OnvifNetworkSettingsTest {
    @TempDir Path directory;

    @Test void persistentPolicyAndRevisionApplyToExistingNetworkInstance() {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("config.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.24-onvif-network-settings.sql")).execute(ds);
        var manager = new OnvifNetworkSettingsManager(new OnvifNetworkSettingsStore(new JdbcTemplate(ds)));
        var settings = new OnvifNetworkSettings(manager, "192.168.21.0/24", false);
        var network = new OnvifNetwork(settings);
        assertEquals(0, settings.read().version());
        assertFalse(network.canDiscover());
        assertEquals("192.168.21.5", network.device("http://192.168.21.5/onvif").getHost());

        var saved = settings.save(List.of("192.168.21.5/32"), true, 0);
        assertEquals(1, saved.version());
        assertTrue(network.canDiscover());
        assertThrows(ResponseStatusException.class, () -> network.device("http://192.168.21.6/onvif"));
        assertThrows(ResponseStatusException.class, () -> settings.save(List.of(), false, 0));
        assertEquals(saved, new OnvifNetworkSettings(manager, "192.168.21.0/24", false).read());

        settings.save(List.of(), false, 1);
        assertFalse(network.enabled());
        assertFalse(network.canDiscover());
        assertThrows(ResponseStatusException.class, () -> network.rtsp(java.net.URI.create("http://192.168.21.5/onvif"), "rtsp://192.168.21.5/live"));
    }

    @Test void tighteningDeploymentAndConcurrentRevisionRemainFailClosed() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("concurrent.db") + "?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.24-onvif-network-settings.sql")).execute(ds);
        var jdbc = new JdbcTemplate(ds);
        var manager = new OnvifNetworkSettingsManager(new OnvifNetworkSettingsStore(jdbc));
        var settings = new OnvifNetworkSettings(manager, "", false);
        var latch = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.Callable<Integer> save = () -> {
            latch.await();
            try {
                settings.save(List.of("192.168.21.0/24"), true, 0);
                return 200;
            } catch (ResponseStatusException e) {
                return e.getStatusCode().value();
            }
        };
        try {
            var first = pool.submit(save);
            var second = pool.submit(save);
            latch.countDown();
            assertEquals(java.util.Set.of(200, 409), java.util.Set.of(
                first.get(5, java.util.concurrent.TimeUnit.SECONDS), second.get(5, java.util.concurrent.TimeUnit.SECONDS)));
        } finally {
            pool.shutdownNow();
        }
        var tightened = new OnvifNetwork(new OnvifNetworkSettings(manager, "192.168.21.5/32", true));
        assertFalse(tightened.canDiscover());
        assertThrows(ResponseStatusException.class, () -> tightened.device("http://192.168.21.5/onvif"));
        jdbc.execute("DROP TABLE tb_onvif_network_setting");
        var error = assertThrows(ResponseStatusException.class,
            () -> new OnvifNetwork(settings).device("http://192.168.21.5/onvif"));
        assertEquals(503, error.getStatusCode().value());
    }

    @Test void rejectsInvalidOrOutOfPolicyAddresses() {
        var settings = new OnvifNetworkSettings(null, "192.168.21.0/24", false);
        for (var subnet : List.of("0.0.0.0/0", "169.254.10.0/24", "8.8.8.8/32", "192.168.22.0/24", "http://192.168.21.5", "192.168.21.5/24")) {
            assertEquals(400, assertThrows(ResponseStatusException.class, () ->
                settings.save(List.of(subnet), true, 0)).getStatusCode().value());
        }
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> settings.save(List.of(), true, 0)).getStatusCode().value());
    }
}
