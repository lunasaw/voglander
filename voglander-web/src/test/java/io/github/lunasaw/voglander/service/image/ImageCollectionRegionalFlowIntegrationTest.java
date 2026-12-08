package io.github.lunasaw.voglander.service.image;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DataSourceUtils;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Binding;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Replacement;

/** Synthetic test profile only; inserted records and settings changes are rolled back. */
class ImageCollectionRegionalFlowIntegrationTest extends BaseTest {
    @Autowired private ImageCollectionRegionService regions;
    @Autowired private ImageCollectionApplicationService collection;
    @Autowired private DeviceService devices;
    @Autowired private DeviceChannelService channels;
    @Autowired private DataSource dataSource;

    @Test
    void explicitBindingMakesChannelSelectableAndRemovalDoesNotRewriteTaskHistory() throws SQLException {
        assertDatabaseEngine();
        String deviceId = "test-region-" + UUID.randomUUID();
        String channelId = "test-channel";
        var now = LocalDateTime.now().withNano(0);
        seedCamera(deviceId, channelId, now);
        String version = regions.directory(null, null).regionVersion();
        assertTrue(regions.directory("440000", version).items().stream().anyMatch(city -> "440100".equals(city.code())));
        long before = regions.settings().revision();
        assertFalse(regions.candidates("440100", version).items().stream().anyMatch(item -> deviceId.equals(item.deviceId())));
        var binding = new Binding(deviceId, channelId, "440100");
        assertThrows(ServiceException.class,
            () -> regions.replace(new Replacement(version, before, List.of(binding, binding))));
        assertThrows(ServiceException.class,
            () -> regions.replace(new Replacement(version, before, List.of(new Binding(deviceId, "wrong-channel", "440100")))));
        var saved = regions.replace(new Replacement(version, before, List.of(binding)));
        assertEquals(before + 1, saved.revision());
        assertEquals(saved, regions.settings());
        assertEquals(channelId, regions.candidates("440000", version).items().get(0).channelId());
        assertTrue(regions.candidates("440600", version).items().isEmpty());

        var start = now.plusHours(1);
        String ownerId = "test-owner-" + UUID.randomUUID();
        var request = new ImageCollectionCreateCommand("Test regional collection", "SCHEDULED", deviceId,
            channelId, start, start.plusMinutes(5), 300L, "PERMANENT", "USER", ownerId, null,
            UUID.randomUUID().toString(), "440000", version);
        var task = collection.create(request);
        var conflict = assertThrows(ServiceException.class, () -> regions.replace(new Replacement(version, before, List.of())));
        assertEquals(409, conflict.getCode());
        regions.replace(new Replacement(version, saved.revision(), List.of()));
        assertTrue(regions.candidates("440000", version).items().isEmpty());
        assertEquals("DATABASE", regions.settings().source());
        assertEquals(task.getTaskId(), collection.create(request).getTaskId());

        var scope = BizTaskAccessScopeDTO.owner("USER", ownerId);
        var cityHistory = collection.getEnrichedPage(null, null, null, null, null, scope, 1, 20, "440100", version);
        assertEquals(1, cityHistory.getTotal());
        assertEquals(task.getTaskId(), cityHistory.getRecords().get(0).getTask().getTaskId());
        assertEquals("440100", cityHistory.getRecords().get(0).getConfig().getCaptureOptions().getString("regionCode"));
        assertEquals(0, collection.getEnrichedPage(null, null, null, null, null, scope, 1, 20, "440600", version).getTotal());
        assertEquals(0, collection.getEnrichedPage(null, null, null, null, null,
            BizTaskAccessScopeDTO.owner("USER", "other"), 1, 20, "440000", version).getTotal());
    }

    private void assertDatabaseEngine() throws SQLException {
        var connection = DataSourceUtils.getConnection(dataSource);
        try {
            String actual = connection.getMetaData().getDatabaseProductName();
            assertEquals(System.getProperty("voglander.test.expected-database", "SQLite"), actual,
                "Verify the actual JDBC engine used by this transaction");
            System.out.println("Verified region-flow JDBC engine: " + actual);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private void seedCamera(String deviceId, String channelId, LocalDateTime now) {
        var device = new DeviceDO();
        device.setCreateTime(now);
        device.setUpdateTime(now);
        device.setDeviceId(deviceId);
        device.setType(1);
        device.setStatus(1);
        device.setName("Synthetic camera");
        device.setIp("127.0.0.1");
        device.setPort(5060);
        device.setRegisterTime(now);
        device.setKeepaliveTime(now);
        device.setServerIp("127.0.0.1");
        assertTrue(devices.save(device));

        var channel = new DeviceChannelDO();
        channel.setCreateTime(now);
        channel.setUpdateTime(now);
        channel.setStatus(1);
        channel.setChannelId(channelId);
        channel.setDeviceId(deviceId);
        channel.setName("Synthetic channel");
        channel.setMissingCount(0);
        assertTrue(channels.save(channel));
    }
}
