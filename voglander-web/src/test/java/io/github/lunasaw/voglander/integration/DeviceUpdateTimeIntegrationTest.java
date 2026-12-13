package io.github.lunasaw.voglander.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

class DeviceUpdateTimeIntegrationTest extends BaseTest {

    @Autowired
    private DeviceService deviceService;

    @Test
    void fillsMissingTimestampAndRefreshesReloadedDevice() throws InterruptedException {
        DeviceDO device = newDevice();
        assertTrue(deviceService.save(device));
        assertNotNull(device.getUpdateTime());

        DeviceDO reloaded = deviceService.getById(device.getId());
        assertNotNull(reloaded);
        LocalDateTime insertedTime = reloaded.getUpdateTime();
        assertNotNull(insertedTime);

        // MySQL 的 DATETIME 只有秒精度，跨秒后用带旧时间的回读实体更新。
        Thread.sleep(1000);
        reloaded.setName("Updated Name for Time Test");
        assertTrue(deviceService.updateById(reloaded));

        DeviceDO updated = deviceService.getById(device.getId());
        assertNotNull(updated);
        assertEquals("Updated Name for Time Test", updated.getName());
        assertNotNull(updated.getUpdateTime());
        assertTrue(updated.getUpdateTime().isAfter(insertedTime));
        assertTrue(updated.getUpdateTime().isAfter(device.getUpdateTime()));
    }

    @Test
    void preservesExplicitInsertTimestamp() {
        DeviceDO device = newDevice();
        LocalDateTime supplied = LocalDateTime.of(2025, 1, 1, 12, 0);
        device.setCreateTime(supplied.minusDays(1));
        device.setUpdateTime(supplied);

        assertTrue(deviceService.save(device));
        assertEquals(supplied, device.getUpdateTime());
        DeviceDO inserted = deviceService.getById(device.getId());
        assertEquals(supplied.minusDays(1), inserted.getCreateTime());
        assertEquals(supplied, inserted.getUpdateTime());
    }

    private DeviceDO newDevice() {
        DeviceDO device = new DeviceDO();
        device.setDeviceId(UniqueKeyFactory.deviceId());
        device.setIp("127.0.0.1");
        device.setServerIp("127.0.0.1");
        device.setPort(5060);
        return device;
    }
}
