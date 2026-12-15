package io.github.lunasaw.voglander.web.api.device;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.cache.DeviceCacheKey;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

/** #372 直接调用正式装配的删除入口，检查提交后的设备缓存与通道写入。 */
class DeviceDeletionCacheTest extends BaseAsyncTest {

    @Autowired
    private DeviceController controller;
    @Autowired
    private DeviceService devices;
    @Autowired
    private DeviceManager manager;
    @Autowired
    private DeviceChannelManager channels;
    @Autowired
    private CacheManager caches;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactions;

    private final List<DeviceDO> fixtures = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (DeviceDO device : fixtures) {
            jdbc.update("DELETE FROM tb_device_channel WHERE device_id = ?", device.getDeviceId());
            devices.removeById(device.getId());
            cache().evict(DeviceCacheKey.byDeviceId(device.getDeviceId()));
            cache().evict(DeviceCacheKey.byId(device.getId()));
        }
    }

    @Test
    void singleDeleteRejectsChannelRecreation() {
        DeviceDO device = seed(UniqueKeyFactory.deviceId());
        DeviceChannelDTO channel = warmViaChannel(device);

        assertEquals(true, controller.deleteOne(device.getId()).getData());
        assertDeleted(device, channel);
        assertEquals(false, controller.deleteOne(device.getId()).getData());
    }

    @Test
    void batchDeleteRejectsChannelRecreationForEachDevice() {
        DeviceDO first = seed(UniqueKeyFactory.deviceId());
        DeviceDO second = seed(UniqueKeyFactory.deviceId());
        DeviceDO kept = seed(UniqueKeyFactory.deviceId());
        DeviceChannelDTO a = warmViaChannel(first);
        DeviceChannelDTO b = warmViaChannel(second);
        DeviceChannelDTO c = warmViaChannel(kept);

        assertEquals(true, controller.deleteBatch(List.of(first.getId(), second.getId())).getData());
        assertAll(() -> assertDeleted(first, a), () -> assertDeleted(second, b));
        assertRetained(kept);
        assertNotNull(channels.createDeviceChannel(c));
        assertEquals(1, channels.countByDeviceId(kept.getDeviceId()));
    }

    @Test
    void protectedDeviceBlocksSingleAndWholeBatch() {
        DeviceDO regular = seed(UniqueKeyFactory.deviceId());
        String cameraId = UniqueKeyFactory.deviceId();
        DeviceDO managed = seed("onvif-" + cameraId);
        jdbc.update("INSERT INTO tb_onvif_device (id, label, server_id, endpoint) VALUES (?, ?, ?, ?)",
            cameraId, "registered", "lab", "http://192.0.2.21/" + cameraId);
        try {
            warmViaChannel(regular);
            warmViaChannel(managed);

            assertEquals(409, controller.deleteOne(managed.getId()).getCode());
            assertRetained(managed);
            assertEquals(409, controller.deleteBatch(List.of(regular.getId(), managed.getId())).getCode());
            assertRetained(regular);
            assertRetained(managed);
        } finally {
            jdbc.update("DELETE FROM tb_onvif_device WHERE id = ?", cameraId);
        }
    }

    @Test
    void rollbackOfBatchDeleteKeepsBothCacheKeys() {
        DeviceDO first = seed(UniqueKeyFactory.deviceId());
        DeviceDO second = seed(UniqueKeyFactory.deviceId());
        warmViaChannel(first);
        warmViaChannel(second);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertEquals(true, controller.deleteBatch(List.of(first.getId(), second.getId())).getData());
            assertNull(devices.getById(first.getId()));
            assertNull(devices.getById(second.getId()));
            status.setRollbackOnly();
        });
        assertRetained(first);
        assertRetained(second);
    }

    private DeviceDO seed(String deviceId) {
        // 直接写入前置记录，避免新增操作的延迟清理掩盖删除遗漏。
        DeviceDO device = new DeviceDO();
        device.setDeviceId(deviceId);
        device.setIp("127.0.0.1");
        device.setServerIp("127.0.0.1");
        device.setPort(5060);
        device.setType(1);
        assertTrue(devices.save(device));
        fixtures.add(device);
        return device;
    }

    private Cache cache() {
        return caches.getCache(DeviceCacheKey.CACHE_NAME);
    }

    private DeviceChannelDTO warmViaChannel(DeviceDO device) {
        DeviceChannelDTO channel = new DeviceChannelDTO();
        channel.setDeviceId(device.getDeviceId());
        channel.setChannelId(UniqueKeyFactory.channelId());
        assertNotNull(channels.createDeviceChannel(channel));
        assertEquals(1, channels.countByDeviceId(device.getDeviceId()));
        assertTrue(channels.deleteDeviceChannel(device.getDeviceId(), channel.getChannelId()));
        assertEquals(0, channels.countByDeviceId(device.getDeviceId()));
        assertNotNull(cache().get(DeviceCacheKey.byDeviceId(device.getDeviceId())));
        // 通道校验只预热业务键，另填入主键以验证两种键都精确失效。
        cache().put(DeviceCacheKey.byId(device.getId()), manager.getDeviceDTOById(device.getId()));
        return channel;
    }

    private void assertRetained(DeviceDO device) {
        assertNotNull(devices.getById(device.getId()));
        assertNotNull(cache().get(DeviceCacheKey.byId(device.getId())));
        assertNotNull(cache().get(DeviceCacheKey.byDeviceId(device.getDeviceId())));
    }

    private void assertDeleted(DeviceDO device, DeviceChannelDTO channel) {
        assertNull(devices.getById(device.getId()));
        String deviceId = device.getDeviceId();
        assertAll(
            () -> assertNull(cache().get(DeviceCacheKey.byId(device.getId()))),
            () -> assertNull(cache().get(DeviceCacheKey.byDeviceId(deviceId))),
            () -> assertNull(manager.getDtoByDeviceId(deviceId)),
            () -> {
                ServiceException denied = assertThrows(ServiceException.class, () -> channels.createDeviceChannel(channel));
                assertEquals(600000, denied.getCode());
                assertTrue(denied.getMessage().contains("设备不存在"));
            },
            () -> assertEquals(0, channels.countByDeviceId(deviceId)));
    }
}
