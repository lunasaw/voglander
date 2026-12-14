package io.github.lunasaw.voglander.manager.manager;

import static io.github.lunasaw.voglander.common.constant.device.DeviceConstant.Status.OFFLINE;
import static io.github.lunasaw.voglander.common.constant.device.DeviceConstant.Status.ONLINE;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.LocalDateTime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.cache.DeviceCacheKey;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.routing.DeviceNodeRouteService;
import io.github.lunasaw.voglander.repository.config.RedisConfig;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

/** #375 通过真实设备缓存和独立的数据库查询区分心跳可见时间与落库时间。 */
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
@TestPropertySource(properties = "voglander.test.heartbeat-window=true")
@Import(DeviceHeartbeatWindowTest.HeartbeatConfig.class)
class DeviceHeartbeatWindowTest extends BaseTest {

    // 应用全包扫描也会发现嵌套的测试配置，只有本测试才应覆盖通用缓存并注册路由服务。
    @TestConfiguration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "voglander.test.heartbeat-window", havingValue = "true")
    static class HeartbeatConfig {
        @Bean
        @Primary
        RedisCacheManager cacheManager(RedisConnectionFactory factory) {
            return new RedisConfig().redisCacheManager(factory);
        }

        @Bean
        DeviceNodeRouteService routeService() {
            return new DeviceNodeRouteService();
        }
    }

    private static final LocalDateTime T = LocalDateTime.of(2026, 12, 10, 10, 0, 0);

    @Autowired private DeviceManager devices;
    @Autowired private RedisCacheManager caches;
    @Autowired private StringRedisTemplate redis;
    @Autowired private DeviceNodeRouteService routes;

    private final String deviceId = UniqueKeyFactory.deviceId();
    private final String key = DeviceCacheKey.byDeviceId(deviceId);
    private final String routeKey = "dev:node:" + deviceId;

    @BeforeEach
    void setUp() {
        createOffline();
        routes.registerDevice(deviceId, "node-375");
        shortenRoute();
    }

    private Long createOffline() {
        DeviceDTO dto = new DeviceDTO();
        dto.setDeviceId(deviceId);
        dto.setType(1);
        dto.setIp("127.0.0.1");
        dto.setPort(5060);
        dto.setServerIp("127.0.0.1");
        dto.setStatus(OFFLINE);
        dto.setKeepaliveTime(T);
        return devices.add(dto);
    }

    @AfterEach
    void cleanup() {
        devices.clearCoalesceCache(deviceId);
        caches.getCache(DeviceCacheKey.CACHE_NAME).evict(key);
        routes.clear(deviceId);
        redis.opsForZSet().remove(DelayedCacheEviction.EVICT_QUEUE_KEY, DeviceCacheKey.CACHE_NAME + "::" + key);
    }

    private void shortenRoute() {
        assertTrue(redis.expire(routeKey, Duration.ofSeconds(20)));
    }

    private void assertNotRenewed() {
        long ttl = redis.getExpire(routeKey);
        assertTrue(ttl > 0 && ttl <= 20, "不应续期或删除路由，TTL=" + ttl);
    }

    private void heartbeat(int offsetSeconds) {
        devices.patchLivenessWithCoalesce(deviceId, ONLINE, T.plusSeconds(offsetSeconds));
    }

    private void assertState(int status, int persisted, int visible) {
        var row = devices.getByDeviceId(deviceId);
        assertEquals(status, row.getStatus(), "SQL status");
        assertEquals(T.plusSeconds(persisted), row.getKeepaliveTime(), "SQL keepalive_time");
        DeviceDTO dto = devices.getDtoByDeviceId(deviceId);
        assertEquals(status, dto.getStatus(), "业务状态");
        assertEquals(T.plusSeconds(visible), dto.getKeepaliveTime(), "业务心跳");
        DeviceDTO cached = caches.getCache(DeviceCacheKey.CACHE_NAME).get(key, DeviceDTO.class);
        assertNotNull(cached);
        assertEquals(status, cached.getStatus(), "Redis status");
        assertEquals(T.plusSeconds(visible), cached.getKeepaliveTime(), "Redis keepaliveTime");
    }

    @Test
    void rejectedHeartbeatDoesNotBlockOnline() {
        devices.patchOfflineTerminal(deviceId);
        assertState(OFFLINE, 0, 0);
        var before = devices.getByDeviceId(deviceId).getUpdateTime();
        heartbeat(-1);
        assertState(OFFLINE, 0, 0);
        assertEquals(before, devices.getByDeviceId(deviceId).getUpdateTime());
        long rejectedTtl = redis.getExpire(routeKey);
        heartbeat(1);
        assertState(ONLINE, 1, 1);
        assertTrue(rejectedTtl > 0 && rejectedTtl <= 20);
        assertTrue(redis.getExpire(routeKey) > 50);
        shortenRoute();
        heartbeat(1);
        assertState(ONLINE, 1, 1);
        assertNotRenewed();
    }

    @Test
    void latestHeartbeatSurvivesDelayedEviction() {
        heartbeat(1);
        assertState(ONLINE, 1, 1);
        var updated = devices.getByDeviceId(deviceId).getUpdateTime();
        shortenRoute();
        heartbeat(2);
        assertState(ONLINE, 1, 2);
        heartbeat(2);
        heartbeat(0);
        assertState(ONLINE, 1, 2);

        var delayed = new DelayedCacheEviction(redis, caches);
        delayed.scheduleEvict(DeviceCacheKey.CACHE_NAME, key);
        delayed.drainDue(System.currentTimeMillis() + 1000);
        assertFalse(redis.hasKey(DeviceCacheKey.CACHE_NAME + "::" + key));
        assertState(ONLINE, 1, 2);
        assertEquals(updated, devices.getByDeviceId(deviceId).getUpdateTime());
        assertNotRenewed();
    }

    @Test
    void offlineAndRecreationDiscardWindow() {
        heartbeat(1);
        heartbeat(2);
        devices.patchOfflineTerminal(deviceId);
        assertState(OFFLINE, 1, 1);
        heartbeat(3);
        assertState(ONLINE, 3, 3);
        Long id = devices.getDtoByDeviceId(deviceId).getId();
        heartbeat(4);
        assertTrue(devices.deleteDevice(deviceId));
        shortenRoute();
        heartbeat(5);
        assertNull(devices.getByDeviceId(deviceId));
        assertNull(devices.getDtoByDeviceId(deviceId));
        assertNull(caches.getCache(DeviceCacheKey.CACHE_NAME).get(key));
        assertNotRenewed();
        assertNotEquals(id, createOffline());
        assertState(OFFLINE, 0, 0);
        heartbeat(1);
        assertState(ONLINE, 1, 1);
    }

    @Test
    void metadataKeepsWindowButStatusChangeDoesNot() {
        heartbeat(1);
        heartbeat(2);
        Long id = devices.getByDeviceId(deviceId).getId();
        DeviceDTO name = new DeviceDTO();
        name.setName("updated");
        devices.updateById(id, name);
        assertState(ONLINE, 1, 2);
        assertEquals("updated", devices.getDtoByDeviceId(deviceId).getName());
        heartbeat(3);
        assertState(ONLINE, 1, 3);
        devices.updateStatus(deviceId, OFFLINE);
        assertState(OFFLINE, 1, 1);
        heartbeat(4);
        assertState(ONLINE, 4, 4);
    }

    @Test
    void expiredWindowAcceptsOnlyNewerHeartbeat() {
        heartbeat(1);
        heartbeat(3);
        // 将本测试上下文的窗口缩为零，触发与真实过期相同的分支。
        long window = (long) ReflectionTestUtils.getField(devices, "coalesceWindowMs");
        assertEquals(30_000L, window);
        try {
            ReflectionTestUtils.setField(devices, "coalesceWindowMs", 0L);
            heartbeat(2);
            assertState(ONLINE, 1, 3);
            heartbeat(4);
            assertState(ONLINE, 4, 4);
        } finally {
            ReflectionTestUtils.setField(devices, "coalesceWindowMs", window);
        }
    }
}
