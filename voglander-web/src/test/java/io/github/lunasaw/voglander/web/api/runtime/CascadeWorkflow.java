package io.github.lunasaw.voglander.web.api.runtime;

import java.util.*;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeClientScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.manager.manager.*;
import io.github.lunasaw.voglander.manager.service.*;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.entity.*;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;
import io.github.lunasaw.voglander.web.api.cascade.*;
import io.github.lunasaw.voglander.web.api.cascade.assembler.CascadeWebAssembler;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class CascadeWorkflow {
    private static boolean patch(Object row, Object changes) {
        var source = new BeanWrapperImpl(changes);
        var target = new BeanWrapperImpl(row);
        for (var field : source.getPropertyDescriptors()) {
            if (!target.isWritableProperty(field.getName())) continue;
            var value = source.getPropertyValue(field.getName());
            if (value != null) target.setPropertyValue(field.getName(), value);
        }
        return true;
    }

    void platformBindingDeduplicationAndRegistrationLifecycle() throws Exception {
        var nodes = new HashMap<Long, CascadePlatformDO>();
        var channels = new HashMap<Long, CascadeChannelDO>();
        var peers = mock(CascadePlatformService.class);
        var lines = mock(CascadeChannelService.class);
        when(peers.save(any())).thenAnswer(c -> {
            CascadePlatformDO p = c.getArgument(0);
            p.setId(27L);
            return nodes.put(p.getId(), p) == null;
        });
        when(peers.getById(anyLong())).thenAnswer(c -> nodes.get(c.getArgument(0)));
        when(peers.updateById(any(CascadePlatformDO.class))).thenAnswer(c -> {
            CascadePlatformDO p = c.getArgument(0);
            return patch(nodes.get(p.getId()), p);
        });
        when(peers.page(any(Page.class), any())).thenAnswer(c ->
            new Page<CascadePlatformDO>(1, 10, nodes.size()).setRecords(List.copyOf(nodes.values())));
        when(peers.removeById(anyLong())).thenAnswer(c -> nodes.remove(c.getArgument(0)) != null);
        when(lines.save(any())).thenAnswer(c -> {
            CascadeChannelDO line = c.getArgument(0);
            line.setId(28L);
            return channels.put(line.getId(), line) == null;
        });
        when(lines.getOne(any())).thenAnswer(c -> channels.values().stream().findFirst().orElse(null));
        when(lines.getById(anyLong())).thenAnswer(c -> channels.get(c.getArgument(0)));
        when(lines.updateById(any(CascadeChannelDO.class))).thenAnswer(c -> {
            CascadeChannelDO line = c.getArgument(0);
            return patch(channels.get(line.getId()), line);
        });
        when(lines.page(any(Page.class), any())).thenAnswer(c ->
            new Page<CascadeChannelDO>(1, 10, channels.size()).setRecords(List.copyOf(channels.values())));
        when(lines.removeById(anyLong())).thenAnswer(c -> channels.remove(c.getArgument(0)) != null);
        var properties = new VoglanderSipClientProperties();
        var jobs = mock(CascadeClientScheduler.class);
        var platforms = new CascadePlatformManager();
        var platform = new CascadePlatformController();
        var assembler = new CascadeWebAssembler();
        setField(platforms, "cascadePlatformService", peers);
        setField(platform, "cascadePlatformManager", platforms);
        setField(platform, "cascadeClientScheduler", jobs);
        setField(platform, "sipClientProperties", properties);
        setField(platform, "cascadeWebAssembler", assembler);
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(c -> new SimpleTransactionStatus());
        var owners = mock(DeviceRegistrationStore.class);
        when(owners.cascadeAssociation(anyString(), anyString()))
            .thenReturn(new DeviceRegistrationStore.CascadeAssociation(1, null, null, true, false));
        var assets = new OnvifDeviceManager(mock(OnvifDeviceStore.class), mock(DeviceManager.class));
        setField(assets, "associations", owners);
        var bindings = new CascadeChannelManager(lines, tx);
        setField(bindings, "onvifDevices", assets);
        setField(bindings, "platforms", platforms);
        var channel = new CascadeChannelController();
        setField(channel, "cascadeChannelManager", bindings);
        setField(channel, "cascadeWebAssembler", assembler);
        var subscription = new CascadeSubscribeController();
        var events = new CascadeSubscribeManager();
        setField(events, "cascadeSubscribeService", mock(CascadeSubscribeService.class));
        setField(subscription, "cascadeSubscribeManager", events);
        var api = new MockScenario(9147884, platform, channel, subscription);
        for (int n = 2; n <= 20; n++) {
            var result = api.call(n);
            if (n == 2) api.bind("platformKey", result.asText());
            if (n == 6) api.bind("bindKey", result.asText());
            if (n == 9) assertEquals(1, channels.size());
            if (n == 12) assertTrue(channels.isEmpty());
        }
        assertTrue(nodes.isEmpty());
        api.verify(15, 58);
        verify(lines).save(any());
        var sequence = inOrder(jobs);
        sequence.verify(jobs).startPlatform(any());
        sequence.verify(jobs).stopPlatform(27L);
        sequence.verify(jobs).refreshRegistrations();
    }
}
