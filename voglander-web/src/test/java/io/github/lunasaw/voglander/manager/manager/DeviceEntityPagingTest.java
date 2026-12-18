package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

@DirtiesContext
class DeviceEntityPagingTest extends BaseTest {

    @TempDir
    static Path directory;

    @Autowired
    private DeviceManager manager;

    @Autowired
    private DeviceService service;

    private final String older = UniqueKeyFactory.deviceId();
    private final String newer = UniqueKeyFactory.deviceId();

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("devices.db") + "?busy_timeout=10000");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @BeforeEach
    void seedDevices() {
        LocalDateTime first = LocalDateTime.of(2026, 1, 1, 0, 0);
        insert(older, first);
        insert(newer, first.plusMinutes(1));
    }

    private void insert(String deviceId, LocalDateTime created) {
        DeviceDO device = new DeviceDO();
        device.setDeviceId(deviceId);
        device.setCreateTime(created);
        device.setIp("127.0.0.1");
        device.setPort(5060);
        device.setServerIp("127.0.0.1");
        assertTrue(service.save(device));
    }

    @Test
    void filtersByDeviceIdBeforePaging() {
        assertEntityPage(older, List.of(older));
    }

    @Test
    void missingDeviceIdReturnsEmptyPage() {
        assertEntityPage(UniqueKeyFactory.deviceId(), List.of());
    }

    @Test
    void unfilteredPagesKeepNewestFirst() {
        assertEntityPage(null, List.of(newer, older));
        Page<DeviceDTO> second = manager.pageQuery(2, 1, DeviceAssembler.toExactQuery(new DeviceDO()));
        assertEquals(2, second.getTotal());
        assertEquals(2, second.getPages());
        assertEquals(2, second.getCurrent());
        assertEquals(1, second.getSize());
        assertEquals(List.of(older), ids(second.getRecords()));
    }

    @Test
    void rejectsInvalidPageBounds() {
        assertThrows(IllegalArgumentException.class, () -> manager.pageQuery(0, 10, DeviceAssembler.toExactQuery(new DeviceDO())));
        assertThrows(IllegalArgumentException.class, () -> manager.pageQuery(1, 0, DeviceAssembler.toExactQuery(new DeviceDO())));
        assertThrows(IllegalArgumentException.class, () -> manager.pageQuery(1, 1001, DeviceAssembler.toExactQuery(new DeviceDO())));
        assertEquals(2, service.count());
        assertEquals(2, manager.count());
    }

    private void assertEntityPage(String deviceId, List<String> expected) {
        DeviceDO filter = new DeviceDO();
        filter.setDeviceId(deviceId);
        assertEquals(expected.size(), service.count(Wrappers.query(filter)));
        assertEquals(expected.size(), manager.count(DeviceAssembler.toExactQuery(filter)));
        assertEquals(expected, ids(manager.listDeviceDTO(DeviceDTO.convertDTO(filter))));

        Page<DeviceDTO> page = manager.pageQuery(1, 10, DeviceAssembler.toExactQuery(filter));
        assertEquals(expected.size(), page.getTotal());
        assertEquals(expected.isEmpty() ? 0 : 1, page.getPages());
        assertEquals(1, page.getCurrent());
        assertEquals(10, page.getSize());
        assertEquals(expected, ids(page.getRecords()));
    }

    private static List<String> ids(List<DeviceDTO> devices) {
        return devices.stream().map(DeviceDTO::getDeviceId).toList();
    }
}
