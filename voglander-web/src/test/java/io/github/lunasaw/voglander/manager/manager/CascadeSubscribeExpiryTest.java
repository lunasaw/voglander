package io.github.lunasaw.voglander.manager.manager;

import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubStatus.ACTIVE;
import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubStatus.EXPIRED;
import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType.ALARM;
import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType.CATALOG;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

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

import io.github.lunasaw.gb28181.common.entity.query.DeviceQuery;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.event.LocalChannelChangeEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeDeviceSupplier;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeEventBridge;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeNotifyPublisher;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeSubscribeHandler;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeSubscribeDTO;
import io.github.lunasaw.voglander.manager.service.CascadeSubscribeService;
import io.github.lunasaw.voglander.repository.entity.CascadeSubscribeDO;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

@DirtiesContext
class CascadeSubscribeExpiryTest extends BaseTest {

    @TempDir static Path directory;
    @Autowired private CascadeSubscribeManager subscriptions;
    @Autowired private CascadeSubscribeService rows;

    private final String platformId = UniqueKeyFactory.serverId();
    private final String channelId = UniqueKeyFactory.channelId();
    private CascadeEventBridge events;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("subscribe.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("sip.client.enabled", () -> false);
    }

    @BeforeEach
    void setUp() {
        var platforms = mock(CascadePlatformManager.class);
        var platform = new CascadePlatformDTO();
        platform.setPlatformId(platformId);
        platform.setEnabled(1);
        platform.setRegisterStatus(1);
        when(platforms.getByPlatformId(platformId)).thenReturn(platform);

        var channels = mock(CascadeChannelManager.class);
        var channel = new CascadeChannelDTO();
        channel.setEnabled(1);
        channel.setLocalDeviceId("device");
        channel.setCascadeChannelId(UniqueKeyFactory.channelId());
        when(channels.getByPlatformAndChannel(platformId, channelId)).thenReturn(channel);
        events = new CascadeEventBridge(new CascadeNotifyPublisher(subscriptions, platforms, channels, new CascadeDeviceSupplier()));
    }

    @Test
    void expiredCatalogStopsBeforeCleanup() {
        try (var clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            var start = LocalDateTime.of(2026, 12, 14, 9, 0, 0);
            clock.when(LocalDateTime::now).thenReturn(start);
            var row = subscribe("101", 1);
            assertEquals(start.plusSeconds(1), row.getExpireTime());
            assertCatalog(row.getId(), ACTIVE, "101");

            var after = row.getExpireTime().plusNanos(1_000_000);
            clock.when(LocalDateTime::now).thenReturn(after);
            assertCatalog(row.getId(), ACTIVE, null);
            assertEquals(1, subscriptions.cleanExpired(after));
            assertCatalog(row.getId(), EXPIRED, null);
        }
    }

    @Test
    void exactDeadlineAndMissingExpiryAreInactive() {
        var row = subscribe("102", 60);
        try (var clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            clock.when(LocalDateTime::now).thenReturn(row.getExpireTime());
            assertCatalog(row.getId(), ACTIVE, null);
        }

        assertTrue(rows.lambdaUpdate().eq(CascadeSubscribeDO::getId, row.getId())
            .set(CascadeSubscribeDO::getExpireTime, null).update());
        assertNull(rows.getById(row.getId()).getExpireTime());
        assertCatalog(row.getId(), ACTIVE, null);
    }

    @Test
    void cancellationAndRenewalRespectLatestSubscription() {
        var original = subscribe("103", 60);
        assertCatalog(original.getId(), ACTIVE, "103");
        subscribe("103", 0);
        assertCatalog(original.getId(), EXPIRED, null);
        var restored = subscribe("104", 60);
        assertEquals(original.getId(), restored.getId());
        assertCatalog(original.getId(), ACTIVE, "104");

        var renewed = subscribe("105", 3600);
        assertEquals(original.getId(), renewed.getId());
        assertTrue(renewed.getExpireTime().isAfter(restored.getExpireTime()));
        try (var clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            clock.when(LocalDateTime::now).thenReturn(restored.getExpireTime().plusSeconds(1));
            assertCatalog(original.getId(), ACTIVE, "105");
        }
    }

    @Test
    void listsKeepTypeAndPlatformBoundaries() {
        var other = UniqueKeyFactory.serverId();
        var shortLived = subscribe("106", 60);
        var alarm = subscriptions.upsertActive(platformId, ALARM, "107", 3600, null);
        var catalog = subscriptions.upsertActive(other, CATALOG, "108", 3600, null);
        subscriptions.upsertActive(other, ALARM, "109", 3600, null);
        assertTrue(subscriptions.expire(other, ALARM));

        try (var clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            clock.when(LocalDateTime::now).thenReturn(shortLived.getExpireTime().plusSeconds(1));
            assertEquals(List.of(catalog), ids(subscriptions.listActiveByType(CATALOG)));
            assertEquals(List.of(alarm), ids(subscriptions.listActiveByType(ALARM)));
            assertEquals(List.of(alarm), ids(subscriptions.listActiveByPlatform(platformId)));
            assertEquals(List.of(catalog), ids(subscriptions.listActiveByPlatform(other)));
        }
    }

    private CascadeSubscribeDTO subscribe(String sn, int expires) {
        var query = new DeviceQuery();
        query.setSn(sn);
        new CascadeSubscribeHandler(subscriptions).onCatalogSubscribe(platformId, expires, query);
        return subscriptions.getByPlatformAndType(platformId, CATALOG);
    }

    private static List<Long> ids(List<CascadeSubscribeDTO> list) {
        return list.stream().map(CascadeSubscribeDTO::getId).toList();
    }

    private void assertCatalog(Long id, int status, String expectedSn) {
        var before = rows.getById(id);
        assertEquals(status, before.getStatus());
        var byType = subscriptions.listActiveByType(CATALOG);
        var byPlatform = subscriptions.listActiveByPlatform(platformId);
        List<String> expected = expectedSn == null ? List.of() : List.of(expectedSn);
        // 同步触发事件，逐次验证实际发送边界，不启动异步线程或 SIP 网络。
        try (var sender = mockStatic(ClientCommandSender.class)) {
            events.onChannelChange(new LocalChannelChangeEvent("device", channelId, "ON"));
            assertAll(
                () -> assertEquals(expected, byType.stream().map(CascadeSubscribeDTO::getSn).toList(), "按类型"),
                () -> assertEquals(expected, byPlatform.stream().map(CascadeSubscribeDTO::getSn).toList(), "按平台"),
                () -> assertEquals(before, rows.getById(id), "读取和通知不得改变订阅"),
                () -> {
                    if (expectedSn != null) {
                        sender.verify(() -> ClientCommandSender.sendSubscribedCatalog(any(), any(), eq(expectedSn), any()));
                    }
                    sender.verifyNoMoreInteractions();
                });
        }
    }
}
