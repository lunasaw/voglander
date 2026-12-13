package io.github.lunasaw.voglander.manager.manager;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.gb28181.common.entity.notify.DeviceOtherUpdateNotify;
import io.github.lunasaw.gb28181.common.entity.response.DeviceItem;
import io.github.lunasaw.gb28181.common.entity.response.DeviceResponse;
import io.github.lunasaw.sipgateway.core.api.BusinessNotifier;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayEvent;
import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier.VoglanderBusinessNotifierFallback;
import io.github.lunasaw.voglander.manager.assembler.DeviceChannelAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.event.InboundEventDispatcher;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;

/** #377 仅控制合成事件的交错点，保留真实回退分发、协议处理、锁、事务、SQL 与分页。 */
@DirtiesContext
class CatalogNotificationOrderingTest extends BaseAsyncTest {

    private static final String CHANNEL = "34020000001320001001";
    private static final String ADDED = "34020000001320001002";
    private static final LocalDateTime INITIAL = LocalDateTime.of(2025, 1, 1, 0, 0);

    @TempDir static Path directory;
    @Autowired private BusinessNotifier notifier;
    @Autowired @Qualifier("sipNotifierExecutor") private ThreadPoolTaskExecutor executor;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private InboundEventDispatcher dispatcher;
    @MockitoSpyBean private DeviceChannelAssembler assembler;
    @MockitoSpyBean private DeviceChannelManager manager;
    @MockitoSpyBean private DeviceChannelService service;

    private final String device = "34020000002" + ThreadLocalRandom.current().nextInt(100000000, 1000000000);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final CompletableFuture<LocalDateTime> catalogTime = new CompletableFuture<>();
    private final CompletableFuture<LocalDateTime> offlineTime = new CompletableFuture<>();

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("ordering.db") + "?busy_timeout=5000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("voglander.event.shard.enabled", () -> false);
    }

    @BeforeEach
    void seed() {
        assertEquals(VoglanderBusinessNotifierFallback.class, AopUtils.getTargetClass(notifier));
        assertEquals(4, executor.getCorePoolSize());
        assertEquals(4, executor.getMaxPoolSize());
        assertEquals("wal", jdbc.queryForObject("PRAGMA journal_mode", String.class));
        jdbc.update("INSERT INTO tb_device(device_id,ip,port,server_ip,status) VALUES(?,'127.0.0.1',5060,'127.0.0.1',1)", device);
        assertEquals(1, manager.batchUpsertWithStatus(device, List.of(channel("seed", 1, INITIAL))));
    }

    @AfterEach
    void cleanup() {
        resume.countDown();
        jdbc.update("DELETE FROM tb_device_channel WHERE device_id=?", device);
        jdbc.update("DELETE FROM tb_device WHERE device_id=?", device);
    }

    @Test
    void newerOfflineSurvivesSuspendedCatalog() throws Exception {
        var catalog = catalog(true);
        LocalDateTime older = catalogTime.get(10, SECONDS);
        try {
            offline(false).get(10, SECONDS);
            assertTrue(offlineTime.get(10, SECONDS).isAfter(older));
            check(CHANNEL, "seed", 0, "CATALOG_NOTIFY", offlineTime.join());
        } finally {
            resume.countDown();
            catalog.get(10, SECONDS);
        }
        check(ADDED, "added", 1, "CATALOG", older);
        check(CHANNEL, "renamed", 0, "CATALOG_NOTIFY", offlineTime.join());
    }

    @Test
    void newerCatalogSurvivesSuspendedOffline() throws Exception {
        var offline = offline(true);
        LocalDateTime older = offlineTime.get(10, SECONDS);
        try {
            catalog(false).get(10, SECONDS);
            assertTrue(catalogTime.get(10, SECONDS).isAfter(older));
            check(CHANNEL, "renamed", 1, "CATALOG", catalogTime.join());
        } finally {
            resume.countDown();
            offline.get(10, SECONDS);
        }
        check(CHANNEL, "renamed", 1, "CATALOG", catalogTime.join());
    }

    @Test
    void offlineAfterCompletedCatalog() throws Exception {
        catalog(false).get(10, SECONDS);
        check(CHANNEL, "renamed", 1, "CATALOG", catalogTime.get(10, SECONDS));
        offline(false).get(10, SECONDS);
        assertTrue(offlineTime.get(10, SECONDS).isAfter(catalogTime.join()));
        check(CHANNEL, "renamed", 0, "CATALOG_NOTIFY", offlineTime.join());
    }

    @Test
    void staleCatalogStillUpdatesMetadata() {
        LocalDateTime seen = INITIAL.plusSeconds(1);
        assertTrue(manager.patchChannelStatus(device, CHANNEL, 0, seen, "CATALOG_NOTIFY"));
        assertEquals(1, manager.batchUpsertWithStatus(device, List.of(channel("stale", 1, seen.minusNanos(1)))));
        check(CHANNEL, "stale", 0, "CATALOG_NOTIFY", seen);
        assertEquals(1, manager.batchUpsertWithStatus(device, List.of(channel("fresh", 1, seen.plusNanos(1)))));
        check(CHANNEL, "fresh", 1, "CATALOG", seen.plusNanos(1));
        assertEquals(1, manager.batchUpsertWithStatus(device, List.of(channel("unknown", null, seen.plusSeconds(1)))));
        check(CHANNEL, "unknown", 1, "CATALOG", seen.plusSeconds(1));
    }

    @Test
    void newerNotificationSurvivesDuplicateFallback() {
        LocalDateTime seen = INITIAL.plusSeconds(2);
        DeviceChannelDTO late = channel("late", 1, INITIAL.plusSeconds(1));
        late.setChannelId(ADDED);
        // 快照后出现同键记录，模拟保存点内的唯一键冲突，保留真实的兜底写入。
        doAnswer(call -> {
            jdbc.update("""
                INSERT INTO tb_device_channel(device_id,channel_id,name,status,last_seen_time,status_source)
                VALUES(?,?,'conflict',0,?,'CATALOG_NOTIFY')
                """, device, ADDED, seen.toString());
            return call.callRealMethod();
        }).when(assembler).dtoToDo(same(late));
        doThrow(new DuplicateKeyException("catalog conflict")).when(service).saveBatch(anyCollection());
        assertEquals(1, manager.batchUpsertWithStatus(device, List.of(late)));
        check(ADDED, "late", 0, "CATALOG_NOTIFY", seen);
    }

    private CompletableFuture<Void> catalog(boolean pause) {
        // 目录已读完本设备快照，尚未写第一行。查询分页也使用该组装器，仅暂停目标行。
        doAnswer(call -> {
            DeviceChannelDTO dto = call.getArgument(0);
            catalogTime.complete(dto.getLastSeenTime());
            if (pause) assertTrue(resume.await(15, SECONDS));
            return call.callRealMethod();
        }).when(assembler).dtoToDo(argThat(dto -> dto != null && "renamed".equals(dto.getName())));

        DeviceResponse response = new DeviceResponse();
        response.setDeviceItemList(List.of(item(CHANNEL, "renamed"), item(ADDED, "added")));
        return send("Catalog", response);
    }

    private CompletableFuture<Void> offline(boolean pause) {
        doAnswer(call -> {
            offlineTime.complete(call.getArgument(3));
            if (pause) assertTrue(resume.await(15, SECONDS));
            return call.callRealMethod();
        }).when(manager).patchChannelStatus(eq(device), eq(CHANNEL), eq(0), any(LocalDateTime.class), eq("CATALOG_NOTIFY"));

        var entry = new DeviceOtherUpdateNotify.OtherItem();
        entry.setDeviceId(CHANNEL);
        entry.setEvent("OFF");
        var notification = new DeviceOtherUpdateNotify();
        notification.setDeviceItemList(List.of(entry));
        return send("NotifyUpdate", notification);
    }

    @SuppressWarnings("unchecked")
    private CompletableFuture<Void> send(String name, Object payload) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        doAnswer(call -> {
            try {
                assertTrue(Thread.currentThread().getName().startsWith("sip-ingress-"));
                call.callRealMethod();
                done.complete(null);
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
                throw failure;
            }
            return null;
        }).when(dispatcher).dispatch(argThat(event -> event != null && name.equals(event.name()) && device.equals(event.deviceId())));
        notifier.notify(new GatewayEvent("gb28181.Response." + name, device, name, System.currentTimeMillis(),
            JSON.parseObject(JSON.toJSONString(payload), Map.class), "isolated"));
        return done;
    }

    private DeviceItem item(String id, String name) {
        DeviceItem item = new DeviceItem();
        item.setDeviceId(id);
        item.setName(name);
        item.setStatus("ON");
        return item;
    }

    private DeviceChannelDTO channel(String name, Integer status, LocalDateTime seen) {
        DeviceChannelDTO dto = new DeviceChannelDTO();
        dto.setDeviceId(device);
        dto.setChannelId(CHANNEL);
        dto.setName(name);
        dto.setStatus(status);
        dto.setStatusSource("CATALOG");
        dto.setLastSeenTime(seen);
        return dto;
    }

    private void check(String id, String name, int status, String source, LocalDateTime seen) {
        var row = jdbc.queryForMap("SELECT name,status,status_source,last_seen_time FROM tb_device_channel WHERE device_id=? AND channel_id=?",
            device, id);
        DeviceChannelDTO query = new DeviceChannelDTO();
        query.setDeviceId(device);
        query.setChannelId(id);
        var page = manager.getPage(query, 1, 10);
        assertEquals(1, page.getTotal());
        var dto = page.getRecords().get(0);
        assertAll(
            () -> assertEquals(name, row.get("name")),
            () -> assertEquals(status, row.get("status")),
            () -> assertEquals(source, row.get("status_source")),
            () -> assertEquals(seen, LocalDateTime.parse(row.get("last_seen_time").toString())),
            () -> assertEquals(name, dto.getName()),
            () -> assertEquals(status, dto.getStatus()),
            () -> assertEquals(source, dto.getStatusSource()),
            () -> assertEquals(seen, dto.getLastSeenTime()));
    }
}
