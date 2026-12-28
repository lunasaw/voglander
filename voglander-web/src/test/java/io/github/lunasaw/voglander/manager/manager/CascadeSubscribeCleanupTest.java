package io.github.lunasaw.voglander.manager.manager;

import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubStatus.ACTIVE;
import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubStatus.EXPIRED;
import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType.CATALOG;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.github.lunasaw.gb28181.common.entity.query.DeviceQuery;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.event.LocalChannelChangeEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeDeviceSupplier;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeEventBridge;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeNotifyPublisher;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeSubscribeHandler;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.service.CascadeSubscribeService;
import io.github.lunasaw.voglander.repository.entity.CascadeSubscribeDO;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

@DirtiesContext
@Import(CascadeSubscribeCleanupTest.CleanupBarrier.class)
class CascadeSubscribeCleanupTest extends BaseAsyncTest {

    @TempDir static Path directory;
    @Autowired private CascadeSubscribeManager subscriptions;
    @Autowired private CascadeSubscribeService rows;
    @Autowired private CleanupBarrier barrier;

    private final String platform = UniqueKeyFactory.serverId();
    private final LocalDateTime cutoff = LocalDateTime.now().withNano(0);

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("subscriptions.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("sip.client.enabled", () -> false);
    }

    @AfterEach
    void cleanup() {
        rows.lambdaUpdate().likeRight(CascadeSubscribeDO::getPlatformId, platform).remove();
    }

    @Test
    void renewalBeforeCleanupWriteSurvives() throws Exception {
        var old = catalog(platform, ACTIVE, cutoff.minusSeconds(1));
        var cleaning = new FutureTask<>(() -> subscriptions.cleanExpired(cutoff));
        barrier.cleaner = new Thread(cleaning);
        barrier.cleaner.start();
        CascadeSubscribeDO renewed;
        try {
            assertTrue(barrier.beforeWrite.await(10, TimeUnit.SECONDS));
            assertEquals(old, rows.getById(old.getId()));
            var query = new DeviceQuery();
            query.setSn("104");
            new CascadeSubscribeHandler(subscriptions).onCatalogSubscribe(platform, 3600, query);
            renewed = rows.getById(old.getId());
            assertEquals("104", renewed.getSn());
            assertEquals(3600, renewed.getExpires());
            assertTrue(renewed.getExpireTime().isAfter(cutoff.plusSeconds(3500)));
            assertEquals(ACTIVE, renewed.getStatus());
            assertCatalogDelivery("104");
        } finally {
            barrier.resume.countDown();
            barrier.cleaner.join(10000);
        }

        int cleaned = cleaning.get(5, TimeUnit.SECONDS);
        assertAll(
            () -> assertEquals(0, cleaned),
            () -> assertEquals(renewed, rows.getById(old.getId())),
            () -> assertCatalogDelivery("104"));
    }

    @Test
    void unrenewedCatalogExpiresOnce() {
        var old = catalog(platform, ACTIVE, cutoff.minusSeconds(1));
        assertEquals(1, subscriptions.cleanExpired(null));
        old.setStatus(EXPIRED);
        assertEquals(old, rows.getById(old.getId()));
        assertCatalogDelivery(null);
        assertEquals(0, subscriptions.cleanExpired(null));
    }

    @Test
    void countsOnlyActiveRowsStrictlyBeforeCutoff() {
        var first = catalog(platform, ACTIVE, cutoff.minusSeconds(1));
        var second = catalog(platform + "-2", ACTIVE, cutoff.minusMinutes(1));
        var inactive = catalog(platform + "-3", EXPIRED, cutoff.minusSeconds(1));
        var equal = catalog(platform + "-4", ACTIVE, cutoff);
        var future = catalog(platform + "-5", ACTIVE, cutoff.plusMinutes(1));
        var undated = catalog(platform + "-6", ACTIVE, null);

        assertEquals(2, subscriptions.cleanExpired(cutoff));
        first.setStatus(EXPIRED);
        second.setStatus(EXPIRED);
        for (var expected : List.of(first, second, inactive, equal, future, undated)) {
            assertEquals(expected, rows.getById(expected.getId()));
        }
        assertEquals(0, subscriptions.cleanExpired(cutoff));
    }

    private CascadeSubscribeDO catalog(String platformId, int status, LocalDateTime expiration) {
        var row = new CascadeSubscribeDO();
        row.setPlatformId(platformId);
        row.setSubType(CATALOG.name());
        row.setSn("103");
        row.setExpires(1);
        row.setExpireTime(expiration);
        row.setStatus(status);
        assertTrue(rows.save(row));
        return rows.getById(row.getId());
    }

    private void assertCatalogDelivery(String sn) {
        var platforms = mock(CascadePlatformManager.class);
        var channels = mock(CascadeChannelManager.class);
        var upper = new CascadePlatformDTO();
        upper.setPlatformId(platform);
        upper.setEnabled(1);
        upper.setRegisterStatus(1);
        upper.setPlatformIp("127.0.0.1");
        var channel = new CascadeChannelDTO();
        channel.setLocalDeviceId("device");
        channel.setCascadeChannelId("mapped");
        channel.setEnabled(1);
        when(platforms.getByPlatformId(platform)).thenReturn(upper);
        when(channels.getByPlatformAndChannel(platform, "local")).thenReturn(channel);
        var publisher = new CascadeNotifyPublisher(subscriptions, platforms, channels, new CascadeDeviceSupplier());
        var active = subscriptions.listActiveByPlatform(platform);
        try (var sender = mockStatic(ClientCommandSender.class)) {
            new CascadeEventBridge(publisher).onChannelChange(new LocalChannelChangeEvent("device", "local", "ON"));
            if (sn == null) {
                assertTrue(active.isEmpty());
                sender.verifyNoInteractions();
            } else {
                assertEquals(1, active.size());
                assertEquals(sn, active.get(0).getSn());
                sender.verify(() -> ClientCommandSender.sendSubscribedCatalog(any(), any(), eq(sn), anyList()));
                sender.verifyNoMoreInteractions();
            }
        }
    }

    // 在真正写入前让续订先提交。旧实现已读到过期快照，单条条件更新则尚未执行。
    @Intercepts(@Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}))
    static class CleanupBarrier implements Interceptor {
        final CountDownLatch beforeWrite = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        Thread cleaner;

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            if (Thread.currentThread() == cleaner) {
                beforeWrite.countDown();
                assertTrue(resume.await(20, TimeUnit.SECONDS));
            }
            return invocation.proceed();
        }
    }
}
