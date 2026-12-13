package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceQueryDTO;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

/**
 * DeviceManager 多条件分页查询测试（S1：设备列表筛选）。
 *
 * <p>
 * 覆盖 {@link DeviceManager#getPage(DeviceQueryDTO, int, int)} 的各筛选分支：
 * deviceId 精确 / name 模糊 / status / type / ip 模糊 / serverIp / 心跳时间范围 / 注册时间范围。
 * </p>
 *
 * @author luna
 */
@DisplayName("DeviceManager 多条件分页查询测试 (S1)")
@Transactional
class DeviceManagerPageQueryTest extends BaseTest {

    @Autowired
    private DeviceManager deviceManager;

    @Autowired
    private JdbcTemplate jdbc;

    private DeviceDTO buildDto(String deviceId, String name, Integer status, Integer type, String ip) {
        DeviceDTO dto = new DeviceDTO();
        dto.setDeviceId(deviceId);
        dto.setName(name);
        dto.setIp(ip);
        dto.setPort(5060);
        dto.setType(type);
        dto.setStatus(status);
        dto.setServerIp("192.168.1.100");
        dto.setRegisterTime(LocalDateTime.now());
        dto.setKeepaliveTime(LocalDateTime.now());
        return dto;
    }

    @Test
    @DisplayName("无条件查询返回分页结果")
    void should_return_page_without_condition() {
        deviceManager.add(buildDto(UniqueKeyFactory.deviceId(), "dev-a", 1, 1, "10.0.0.1"));
        Page<DeviceDTO> page = deviceManager.getPage(new DeviceQueryDTO(), 1, 10);
        assertNotNull(page);
        assertTrue(page.getTotal() >= 1);
    }

    @Test
    @DisplayName("deviceId 精确筛选只命中目标设备")
    void should_filter_by_device_id() {
        String target = UniqueKeyFactory.deviceId();
        deviceManager.add(buildDto(target, "dev-target", 1, 1, "10.0.0.1"));
        deviceManager.add(buildDto(UniqueKeyFactory.deviceId(), "dev-other", 1, 1, "10.0.0.2"));

        DeviceQueryDTO q = new DeviceQueryDTO();
        q.setDeviceId(target);
        Page<DeviceDTO> page = deviceManager.getPage(q, 1, 10);
        assertEquals(1, page.getTotal());
        assertEquals(target, page.getRecords().get(0).getDeviceId());
    }

    @Test
    @DisplayName("name 模糊筛选")
    void should_filter_by_name_like() {
        String token = "luna" + System.nanoTime();
        deviceManager.add(buildDto(UniqueKeyFactory.deviceId(), token + "-cam", 1, 1, "10.0.0.1"));

        DeviceQueryDTO q = new DeviceQueryDTO();
        q.setName(token);
        Page<DeviceDTO> page = deviceManager.getPage(q, 1, 10);
        assertEquals(1, page.getTotal());
    }

    @Test
    @DisplayName("status 筛选")
    void should_filter_by_status() {
        String online = UniqueKeyFactory.deviceId();
        String offline = UniqueKeyFactory.deviceId();
        deviceManager.add(buildDto(online, "on", 1, 1, "10.0.0.1"));
        deviceManager.add(buildDto(offline, "off", 0, 1, "10.0.0.2"));

        DeviceQueryDTO q = new DeviceQueryDTO();
        q.setDeviceId(offline);
        q.setStatus(0);
        Page<DeviceDTO> page = deviceManager.getPage(q, 1, 10);
        assertEquals(1, page.getTotal());
        assertEquals(0, page.getRecords().get(0).getStatus());

        q.setStatus(1);
        assertEquals(0, deviceManager.getPage(q, 1, 10).getTotal(), "offline 设备用 status=1 应查不到");
    }

    @Test
    @DisplayName("ip 模糊筛选")
    void should_filter_by_ip_like() {
        String dev = UniqueKeyFactory.deviceId();
        deviceManager.add(buildDto(dev, "ipdev", 1, 1, "172.31.55.99"));

        DeviceQueryDTO q = new DeviceQueryDTO();
        q.setDeviceId(dev);
        q.setIp("172.31.55");
        assertEquals(1, deviceManager.getPage(q, 1, 10).getTotal());
    }

    @Test
    @DisplayName("心跳时间范围筛选（范围外查不到）")
    void should_filter_by_keepalive_time_range() {
        String dev = UniqueKeyFactory.deviceId();
        deviceManager.add(buildDto(dev, "kdev", 1, 1, "10.0.0.1"));

        DeviceQueryDTO in = new DeviceQueryDTO();
        in.setDeviceId(dev);
        in.setKeepaliveTimeStart(LocalDateTime.now().minusHours(1));
        in.setKeepaliveTimeEnd(LocalDateTime.now().plusHours(1));
        assertEquals(1, deviceManager.getPage(in, 1, 10).getTotal());

        DeviceQueryDTO out = new DeviceQueryDTO();
        out.setDeviceId(dev);
        out.setKeepaliveTimeStart(LocalDateTime.now().plusDays(1));
        assertEquals(0, deviceManager.getPage(out, 1, 10).getTotal());
    }

    @Test
    @DisplayName("注册时间范围筛选")
    void should_filter_by_register_time_range() {
        String dev = UniqueKeyFactory.deviceId();
        deviceManager.add(buildDto(dev, "rdev", 1, 1, "10.0.0.1"));

        DeviceQueryDTO q = new DeviceQueryDTO();
        q.setDeviceId(dev);
        q.setRegisterTimeStart(LocalDateTime.now().minusHours(1));
        q.setRegisterTimeEnd(LocalDateTime.now().plusHours(1));
        assertEquals(1, deviceManager.getPage(q, 1, 10).getTotal());
    }

    @Test
    @DisplayName("SQLite 默认时间与显式写入的同一时间按相同边界筛选")
    void should_match_default_and_explicit_device_times() {
        DeviceDTO defaults = insertAndRead(null, null);
        DeviceDTO explicit = insertAndRead(defaults.getRegisterTime(), defaults.getKeepaliveTime());
        assertAll(() -> assertTimeRanges(defaults, ' '), () -> assertTimeRanges(explicit, 'T'));
    }

    @Test
    @DisplayName("响应毫秒含整毫秒内的微秒和纳秒，不向下一毫秒舍入")
    void should_include_submillisecond_device_times() {
        LocalDateTime time = LocalDateTime.of(2026, 12, 10, 10, 0);
        assertTimeRanges(insertAndRead(time.withNano(123_456_000), time.withNano(999_999_999)), 'T');
    }

    @Test
    @DisplayName("整毫秒和整分的起止边界均包含，前后相邻毫秒排除")
    void should_match_exact_millisecond_and_minute_boundaries() {
        LocalDateTime time = LocalDateTime.of(2026, 12, 10, 10, 0);
        assertTimeRanges(insertAndRead(time.withNano(123_000_000), time), 'T');
    }

    private DeviceDTO insertAndRead(LocalDateTime register, LocalDateTime keepalive) {
        DeviceDTO device = buildDto(UniqueKeyFactory.deviceId(), "range", 1, 1, "192.0.2.1");
        device.setRegisterTime(register);
        device.setKeepaliveTime(keepalive);
        DeviceDTO read = deviceManager.getDeviceDTOById(deviceManager.add(device));
        if (register != null) {
            assertEquals(register, read.getRegisterTime());
            assertEquals(keepalive, read.getKeepaliveTime());
        }
        return read;
    }

    private Map<String, Object> storedTimes(String deviceId) {
        return jdbc.queryForMap("SELECT register_time, keepalive_time FROM tb_device WHERE device_id = ?", deviceId);
    }

    private void assertTimeRanges(DeviceDTO device, char separator) {
        var before = storedTimes(device.getDeviceId());
        assertEquals(separator, before.get("register_time").toString().charAt(10));
        assertEquals(separator, before.get("keepalive_time").toString().charAt(10));
        assertAll(
            () -> assertBounds(device, true, device.registerTimeToEpochMilli()),
            () -> assertBounds(device, false, device.keepaliveTimeToEpochMilli()),
            () -> assertEquals(before, storedTimes(device.getDeviceId())));
    }

    private void assertBounds(DeviceDTO device, boolean register, long epochMillis) {
        LocalDateTime at = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault());
        LocalDateTime before = at.minus(1, ChronoUnit.MILLIS);
        LocalDateTime after = at.plus(1, ChronoUnit.MILLIS);
        assertAll(register ? "注册时间" : "心跳时间",
            () -> assertPage(device, register, at.toLocalDate().atStartOfDay(), null, 1),
            () -> assertPage(device, register, at, null, 1),
            () -> assertPage(device, register, null, at, 1),
            () -> assertPage(device, register, at, at, 1),
            () -> assertPage(device, register, null, after, 1),
            () -> assertPage(device, register, after, null, 0),
            () -> assertPage(device, register, null, before, 0));
    }

    private void assertPage(DeviceDTO device, boolean register, LocalDateTime start, LocalDateTime end, int expected) {
        DeviceQueryDTO query = new DeviceQueryDTO();
        query.setDeviceId(device.getDeviceId());
        if (register) {
            query.setRegisterTimeStart(start);
            query.setRegisterTimeEnd(end);
        } else {
            query.setKeepaliveTimeStart(start);
            query.setKeepaliveTimeEnd(end);
        }
        Page<DeviceDTO> page = deviceManager.getPage(query, 1, 5);
        assertEquals(expected, page.getTotal(), () -> "start=" + start + ", end=" + end);
        assertEquals(1, page.getCurrent());
        assertEquals(5, page.getSize());
        assertEquals(expected, page.getPages());
        assertEquals(expected, page.getRecords().size());
        if (expected == 1) {
            DeviceDTO row = page.getRecords().get(0);
            assertEquals(device.getDeviceId(), row.getDeviceId());
            assertEquals(device.getRegisterTime(), row.getRegisterTime());
            assertEquals(device.getKeepaliveTime(), row.getKeepaliveTime());
        }
    }

    @Test
    @DisplayName("非法分页参数抛异常")
    void should_throw_on_invalid_page_args() {
        assertThrows(IllegalArgumentException.class, () -> deviceManager.getPage(new DeviceQueryDTO(), 0, 10));
        assertThrows(IllegalArgumentException.class, () -> deviceManager.getPage(new DeviceQueryDTO(), 1, 0));
    }
}
