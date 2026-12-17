package io.github.lunasaw.voglander.service.image;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionBindingStore;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Binding;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Replacement;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Settings;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;

class ImageCollectionRegionRevisionTest {
    @TempDir Path home;

    private final TianyanRegionCatalog catalog = new TianyanRegionCatalog(false, "", "", "");
    private final DeviceManager devices = mock(DeviceManager.class);
    private final DeviceChannelManager channels = mock(DeviceChannelManager.class);

    @Test
    void atomicReplacementSurvivesReconstructionAndRejection() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + home.resolve("bindings.db") + "?busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.20-image-collection-region-settings.sql"))
            .execute(source);
        verifyReplacements(source);
    }

    void verifyReplacements(DataSource source) throws Exception {
        var device = new DeviceDTO();
        device.setDeviceId("d");
        when(devices.getDtoByDeviceId("d")).thenReturn(device);
        for (String id : List.of("a", "b")) {
            var channel = new DeviceChannelDTO();
            channel.setDeviceId("d");
            channel.setChannelId(id);
            when(channels.getDtoByDeviceId("d", id)).thenReturn(channel);
        }
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO tb_image_collection_region_setting(id, revision) VALUES (2, 9)");
        var initial = service(source).settings();
        assertEquals("LEGACY", initial.source());
        assertEquals(0, initial.revision());
        for (long revision = 0; revision < 2; revision++) {
            var gate = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            var left = change(revision, "440100");
            var right = change(revision, "440600");
            try {
                var a = pool.submit(() -> attempt(service(source), left, gate));
                var b = pool.submit(() -> attempt(service(source), right, gate));
                var first = a.get(15, TimeUnit.SECONDS);
                var second = b.get(15, TimeUnit.SECONDS);
                assertNotEquals(first == null, second == null);
                var winner = first == null ? second : first;
                assertEquals(revision + 1, winner.revision());
                assertEquals((first == null ? right : left).bindings(), winner.bindings());
                assertEquals(winner, service(source).settings());
                assertEquals(409, assertThrows(ServiceException.class, () -> service(source).replace(left)).getCode());
                assertEquals(winner, service(source).settings());
            } finally {
                pool.shutdownNow();
            }
        }
        var before = service(source).settings();
        assertEquals(409, assertThrows(ServiceException.class, () -> service(source).replace(
            new Replacement(catalog.version(), 2L, before.bindings(), "obsolete"))).getCode());
        for (long invalid : new long[]{-1, 9_007_199_254_740_991L}) {
            assertThrows(ServiceException.class, () -> service(source).replace(change(invalid, "440100")));
        }
        assertEquals(before, service(source).settings());
        var cleared = service(source).replace(new Replacement(catalog.version(), 2L, List.of()));
        assertEquals(new Settings(catalog.version(), 3, "DATABASE", List.of(), catalog.bindingIdentity()), cleared);
        assertEquals(cleared, service(source).settings());
        assertEquals(9L, jdbc.queryForObject("SELECT revision FROM tb_image_collection_region_setting WHERE id = 2", Long.class));
    }

    private Settings attempt(ImageCollectionRegionService service, Replacement replacement, CyclicBarrier gate) throws Exception {
        gate.await(10, TimeUnit.SECONDS);
        try {
            return service.replace(replacement);
        } catch (ServiceException conflict) {
            assertEquals(409, conflict.getCode());
            return null;
        }
    }

    private Replacement change(long revision, String code) {
        return new Replacement(catalog.version(), revision,
            List.of(new Binding("d", "a", code), new Binding("d", "b", code)), catalog.bindingIdentity());
    }

    private ImageCollectionRegionService service(DataSource source) {
        var store = new ImageCollectionRegionBindingStore(new JdbcTemplate(source));
        return new ImageCollectionRegionService(catalog, devices, channels,
            new ImageCollectionRegionBindingManager(store), catalog.version(), "d/a=440100");
    }
}
