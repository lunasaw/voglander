package io.github.lunasaw.voglander.web.api.runtime;

import java.util.*;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.manager.assembler.*;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.manager.*;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.repository.cache.redis.*;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.entity.*;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.assembler.DeviceWebAssembler;
import io.github.lunasaw.voglander.web.api.channel.DeviceChannelController;
import io.github.lunasaw.voglander.web.api.channel.assembler.DeviceChannelWebAssembler;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.CacheManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

@SuppressWarnings({"unchecked", "rawtypes"})
class DeviceWorkflow {
    private final Map<Long, DeviceDO> devices = new LinkedHashMap<>();
    private final Map<Long, DeviceChannelDO> channels = new LinkedHashMap<>();
    private final DeviceController assets = new DeviceController();
    private final DeviceChannelController inputs = new DeviceChannelController();
    private final DeviceRegistrationStore owner = mock(DeviceRegistrationStore.class);
    private long key = 210;

    DeviceWorkflow() throws Exception {
        var config = new MybatisConfiguration();
        for (var type : List.of(DeviceDO.class, DeviceChannelDO.class)) {
            if (TableInfoHelper.getTableInfo(type) == null) {
                TableInfoHelper.initTableInfo(new MapperBuilderAssistant(config, "mock"), type);
            }
        }
        var rows = mock(DeviceService.class);
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(c -> mock(SimpleTransactionStatus.class));
        var constructor = DeviceRegistrationManager.class.getDeclaredConstructor(DeviceRegistrationStore.class, DeviceService.class);
        constructor.setAccessible(true);
        var registration = constructor.newInstance(owner, rows);
        setField(registration, "transactionManager", tx);
        when(owner.lockForWrite(anyList(), anyList())).thenAnswer(c -> {
            List<Long> ids = c.getArgument(0);
            return new DeviceRegistrationStore.LockedAssets(false, ids.stream().map(devices::get).filter(Objects::nonNull)
                .map(d -> new DeviceRegistrationStore.Asset(d.getId(), d.getDeviceId(), null)).toList());
        });
        ObjectProvider<DeviceRegistrationManager> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(registration);
        var manager = new DeviceManager();
        var cache = mock(CacheManager.class);
        setField(manager, "deviceService", rows);
        setField(manager, "deviceAssembler", new DeviceAssembler());
        setField(manager, "registrations", provider);
        setField(manager, "cacheManager", cache);
        setField(manager, "delayedEviction", mock(DelayedCacheEviction.class));
        setField(assets, "deviceManager", manager);
        setField(assets, "registrations", registration);
        setField(assets, "deviceWebAssembler", new DeviceWebAssembler());
        setField(assets, "deviceSubscriptionManager", mock(DeviceSubscriptionManager.class));
        when(rows.getById(anyLong())).thenAnswer(c -> devices.get(c.getArgument(0)));
        when(rows.getOne(any())).thenAnswer(c -> devices.values().stream().findFirst().orElse(null));
        when(rows.listByIds(any())).thenAnswer(c -> List.copyOf(devices.values()));
        when(rows.save(any())).thenAnswer(c -> {
            DeviceDO d = c.getArgument(0);
            d.setId(++key);
            return devices.put(key, d) == null;
        });
        when(rows.updateById(any(DeviceDO.class))).thenAnswer(c -> {
            DeviceDO d = c.getArgument(0);
            return devices.replace(d.getId(), d) != null;
        });
        when(rows.count()).thenAnswer(c -> (long) devices.size());
        when(rows.count(any())).thenAnswer(c -> (long) devices.size());
        when(rows.list(any(Wrapper.class))).thenAnswer(c -> List.copyOf(devices.values()));
        when(rows.page(any(Page.class), any())).thenAnswer(c -> page(c.getArgument(0), devices));
        when(rows.removeById(anyLong())).thenAnswer(c -> devices.remove(c.getArgument(0)) != null);
        LambdaQueryChainWrapper<DeviceDO> chain = mock(LambdaQueryChainWrapper.class, RETURNS_SELF);
        doReturn(chain).when(chain).in(any(), anyCollection());
        when(rows.lambdaQuery()).thenReturn(chain);
        when(chain.list()).thenAnswer(c -> List.copyOf(devices.values()));
        when(rows.removeBatchByIds(any())).thenAnswer(c -> devices.keySet().removeAll(c.getArgument(0)));

        var lines = mock(DeviceChannelService.class);
        var channel = new DeviceChannelManager();
        setField(assets, "deviceChannelManager", channel);
        setField(channel, "deviceChannelService", lines);
        setField(channel, "deviceChannelAssembler", new DeviceChannelAssembler());
        setField(channel, "deviceManager", manager);
        setField(channel, "cacheManager", cache);
        setField(channel, "redisCache", mock(RedisCache.class));
        var locks = mock(RedisLockUtil.class);
        when(locks.acquireForWrite(anyString(), anyInt())).thenReturn(mock(RedisLockUtil.WriteLock.class));
        setField(channel, "redisLockUtil", locks);
        setField(inputs, "deviceChannelManager", channel);
        setField(inputs, "deviceChannelWebAssembler", new DeviceChannelWebAssembler());
        when(lines.getById(anyLong())).thenAnswer(c -> channels.get(c.getArgument(0)));
        when(lines.getOne(any())).thenAnswer(c -> {
            AbstractWrapper<?, ?, ?> filter = c.getArgument(0);
            filter.getSqlSegment();
            var values = filter.getParamNameValuePairs().values();
            return channels.values().stream().filter(d -> values.stream().allMatch(v ->
                Objects.equals(v, d.getId()) || Objects.equals(v, d.getDeviceId()) || Objects.equals(v, d.getChannelId())
                    || Objects.equals(v, d.getStatus()) || Objects.equals(v, d.getName()) || v.equals("%" + d.getName() + "%")))
                .findFirst().orElse(null);
        });
        when(lines.save(any())).thenAnswer(c -> {
            DeviceChannelDO d = c.getArgument(0);
            d.setId(++key);
            return channels.put(key, d) == null;
        });
        when(lines.updateById(any(DeviceChannelDO.class))).thenAnswer(c -> {
            DeviceChannelDO d = c.getArgument(0);
            return channels.replace(d.getId(), d) != null;
        });
        when(lines.page(any(Page.class), any())).thenAnswer(c -> page(c.getArgument(0), channels));
        when(lines.list(any(Wrapper.class))).thenAnswer(c -> List.copyOf(channels.values()));
        when(lines.removeById(anyLong())).thenAnswer(c -> channels.remove(c.getArgument(0)) != null);
        when(lines.remove(any())).thenAnswer(c -> { channels.clear(); return true; });
    }

    private static <T> Page<T> page(Page<T> page, Map<Long, T> rows) {
        page.setTotal(rows.size());
        return page.setRecords(List.copyOf(rows.values()));
    }

    void deviceReadAfterRenameAndDelete() throws Exception {
        var api = new MockScenario(9147863, assets);
        api.bind("qaDevice", api.call(2).asText());
        for (int n = 3; n <= 7; n++) api.call(n);
        assertTrue(devices.isEmpty());
        api.verify(4, 18);
    }

    void bulkMutationAndRegisteredAssetRefusal() throws Exception {
        var api = new MockScenario(9147882, assets);
        api.call(2);
        api.bind("devKey", api.call(3).required("id").asText());
        for (int n = 4; n <= 12; n++) api.call(n);
        assertTrue(devices.isEmpty());
        // This case has a pre-existing ownership record in the independent registration store.
        when(owner.hasRegistration(anyList())).thenReturn(true);
        api.call(13);
        assertTrue(devices.isEmpty());
        api.verify(11, 36);
    }

    void channelAliasesAndStaleNameDeletion() throws Exception {
        var api = new MockScenario(9147883, assets, inputs);
        api.bind("qaDevice", api.call(2).asText());
        for (int n = 3; n <= 25; n++) {
            var data = api.call(n);
            if (List.of(3, 7, 13, 14, 18).contains(n)) api.bind("ck", data.asText());
            if (n == 9) assertEquals(1, channels.size());
            if (List.of(11, 16, 22).contains(n)) assertTrue(channels.isEmpty());
        }
        assertTrue(devices.isEmpty());
        api.verify(15, 73);
    }
}
