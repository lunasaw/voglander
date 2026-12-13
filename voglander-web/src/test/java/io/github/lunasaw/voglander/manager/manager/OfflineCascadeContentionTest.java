package io.github.lunasaw.voglander.manager.manager;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.gb28181.common.entity.response.DeviceItem;
import io.github.lunasaw.gb28181.common.entity.response.DeviceResponse;
import io.github.lunasaw.sipgateway.core.api.BusinessNotifier;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayEvent;
import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.manager.assembler.DeviceChannelAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

/** #378 R1：关闭分片，合成内部事件走真实的四线程回退通知器、SQLite 和 Redis。 */
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
@TestPropertySource(properties = {
    "voglander.event.shard.enabled=false",
    "voglander.device-channel.cascade-offline-batch-size=1",
    "server.address=127.0.0.1",
    "local.sip.server.enabled=false",
    "local.sip.client.enabled=false"
})
@Import(OfflineCascadeContentionTest.Receipts.class)
@DirtiesContext
@Execution(ExecutionMode.SAME_THREAD)
class OfflineCascadeContentionTest extends BaseAsyncTest {
    @TempDir static Path directory;
    @Autowired private BusinessNotifier notifier;
    @Autowired @Qualifier("sipNotifierExecutor") private ThreadPoolTaskExecutor executor;
    @Autowired private DeviceChannelManager channels;
    @Autowired private RedisCache redis;
    @Autowired private JdbcTemplate sql;
    @Autowired private Receipts receipts;
    @MockitoSpyBean private DeviceChannelAssembler assembler;

    private final String device = UniqueKeyFactory.deviceId();
    private final String other = UniqueKeyFactory.deviceId();
    private final String channel = UniqueKeyFactory.channelId();
    private final String lock = "DCS_LOCK_device:channel:lock:" + device;
    private final CountDownLatch release = new CountDownLatch(1);

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("offline.db") + "?busy_timeout=10000");
    }

    @BeforeEach
    void seed() throws InterruptedException {
        assertEquals(4, executor.getCorePoolSize());
        assertEquals(4, executor.getMaxPoolSize());
        for (String id : List.of(device, other)) {
            sql.update("INSERT INTO tb_device(device_id,ip,port,server_ip,status,keepalive_time) "
                + "VALUES(?,'127.0.0.1',5060,'127.0.0.1',1,?)", id, "2020-01-01T00:00:00");
            catalog(id, "seed", channel);
            receipts.expect(id, "device.catalog");
            assertState(id, 1, 1, "CATALOG", "seed");
        }
    }

    @AfterEach
    void cleanup() {
        release.countDown();
        await().atMost(15, SECONDS).until(() -> executor.getActiveCount() == 0);
        sql.update("DELETE FROM tb_device_channel WHERE device_id IN (?,?)", device, other);
        sql.update("DELETE FROM tb_device WHERE device_id IN (?,?)", device, other);
    }

    @Test
    void sequentialOfflineCascadesOnlyOwnChannels() throws InterruptedException {
        for (int i = 0; i < 2; i++) {
            lifecycle("Offline");
            receipts.expect(device, "device.offline");
            assertState(device, 0, 0, "OFFLINE_CASCADE", "seed");
            assertState(other, 1, 1, "CATALOG", "seed");
            assertFalse(redis.hasKey(lock));
        }
    }

    @Test
    void longCatalogDoesNotLoseOffline() throws InterruptedException {
        String second = UniqueKeyFactory.channelId();
        holdCatalog(channel, second);
        try {
            lifecycle("Offline");
            await().atMost(3, SECONDS).until(() -> deviceStatus(device) == 0);
            catalog(other, "independent", channel);
            receipts.expect(other, "device.catalog");
            assertState(other, 1, 1, "CATALOG", "independent");

            // 真正跨过旧 tryLock 的 10 秒等待窗口，目录仍持有 30 秒租期内的同一把锁。
            assertFalse(release.await(11, SECONDS));
            receipts.expect(device, "device.offline");
            assertTrue(redis.getExpire(lock) > 0);
            assertState(device, 0, 1, "CATALOG", "seed");
        } finally {
            release.countDown();
        }
        receipts.expect(device, "device.catalog");
        await().atMost(5, SECONDS).untilAsserted(() -> {
            assertChannel(device, channel, 0, "OFFLINE_CASCADE", "held");
            assertChannel(device, second, 0, "OFFLINE_CASCADE", "held");
            assertFalse(redis.hasKey(lock));
        });
        assertEquals(0, deviceStatus(device));
        assertState(other, 1, 1, "CATALOG", "independent");
    }

    @Test
    void newerOnlineSupersedesWaitingOffline() throws InterruptedException {
        holdCatalog(channel);
        try {
            lifecycle("Offline");
            await().atMost(3, SECONDS).until(() -> deviceStatus(device) == 0);
            lifecycle("Online");
            receipts.expect(device, "device.online");
            assertEquals(1, deviceStatus(device));
        } finally {
            release.countDown();
        }
        receipts.expect(device, "device.catalog");
        receipts.expect(device, "device.offline");
        // 覆盖目录解锁后的延迟重试窗口，防止在旧任务实际执行前提前通过。
        await().during(1500, MILLISECONDS).atMost(4, SECONDS).untilAsserted(() ->
            assertState(device, 1, 1, "CATALOG", "held"));
        assertFalse(redis.hasKey(lock));
    }

    @Test
    void disabledCascadeLeavesChannelsOnline() throws InterruptedException {
        ReflectionTestUtils.setField(channels, "enableOfflineCascade", false);
        try {
            lifecycle("Offline");
            receipts.expect(device, "device.offline");
            assertState(device, 0, 1, "CATALOG", "seed");
            assertFalse(redis.hasKey(lock));
        } finally {
            ReflectionTestUtils.setField(channels, "enableOfflineCascade", true);
        }
    }

    // 和原探针一样，暂停目录快照之后的 DTO 转换，不替换锁、事务或写入。
    private void holdCatalog(String... channelIds) throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        doAnswer(call -> {
            held.countDown();
            assertTrue(release.await(24, SECONDS));
            return call.callRealMethod();
        }).when(assembler).dtoToDo(argThat(dto -> dto != null && device.equals(dto.getDeviceId())
            && channel.equals(dto.getChannelId()) && "held".equals(dto.getName())));
        catalog(device, "held", channelIds);
        assertTrue(held.await(4, SECONDS));
        assertTrue(redis.hasKey(lock));
    }

    private void lifecycle(String action) {
        notifier.notify(new GatewayEvent("gb28181.Lifecycle." + action, device, UniqueKeyFactory.callId(),
            System.currentTimeMillis(), Map.of(), "isolated"));
    }

    @SuppressWarnings("unchecked")
    private void catalog(String id, String name, String... channelIds) {
        DeviceResponse catalog = new DeviceResponse();
        var items = new ArrayList<DeviceItem>();
        for (String cid : channelIds) {
            DeviceItem item = new DeviceItem();
            item.setDeviceId(cid);
            item.setName(name);
            item.setStatus("ON");
            items.add(item);
        }
        catalog.setDeviceItemList(items);
        notifier.notify(new GatewayEvent("gb28181.Response.Catalog", id, UniqueKeyFactory.callId(),
            System.currentTimeMillis(), JSON.parseObject(JSON.toJSONString(catalog), Map.class), "isolated"));
    }

    private int deviceStatus(String id) {
        return sql.queryForObject("SELECT status FROM tb_device WHERE device_id=?", Integer.class, id);
    }

    private void assertState(String id, int parent, int status, String source, String name) {
        assertEquals(parent, deviceStatus(id));
        assertChannel(id, channel, status, source, name);
    }

    private void assertChannel(String id, String cid, int status, String source, String name) {
        var row = sql.queryForMap("SELECT status, status_source, name FROM tb_device_channel WHERE device_id=? AND channel_id=?", id, cid);
        var query = new DeviceChannelDTO();
        query.setDeviceId(id);
        query.setChannelId(cid);
        var page = channels.getPage(query, 1, 10);
        assertEquals(1, page.getTotal());
        var result = page.getRecords().get(0);
        assertAll(
            () -> assertEquals(status, row.get("status")),
            () -> assertEquals(source, row.get("status_source")),
            () -> assertEquals(name, row.get("name")),
            () -> assertEquals(status, result.getStatus()),
            () -> assertEquals(source, result.getStatusSource()),
            () -> assertEquals(name, result.getName()));
    }

    static class Receipts {
        private final Map<String, LinkedBlockingQueue<String>> signals = new ConcurrentHashMap<>();

        @EventListener
        public void receive(SseRelayEvent event) {
            if (event.getTopic().startsWith("device.")) {
                queue(event.getData().get("deviceId") + event.getTopic()).add(Thread.currentThread().getName());
            }
        }

        void expect(String id, String topic) throws InterruptedException {
            String thread = queue(id + topic).poll(4, SECONDS);
            assertNotNull(thread, topic);
            assertTrue(thread.startsWith("sip-ingress-"), thread);
        }

        private LinkedBlockingQueue<String> queue(String key) {
            return signals.computeIfAbsent(key, k -> new LinkedBlockingQueue<>());
        }
    }
}
