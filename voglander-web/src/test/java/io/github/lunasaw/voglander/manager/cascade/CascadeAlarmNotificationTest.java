package io.github.lunasaw.voglander.manager.cascade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mockStatic;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.gb28181.common.entity.query.DeviceAlarmQuery;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubStatus;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType;
import io.github.lunasaw.voglander.common.event.AlarmCreatedEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeEventBridge;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeNotifyPublisher;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeSubscribeHandler;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.CascadeSubscribeManager;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

class CascadeAlarmNotificationTest extends BaseTest {

    @Autowired
    private CascadePlatformManager platforms;
    @Autowired
    private CascadeChannelManager channels;
    @Autowired
    private CascadeSubscribeManager subscriptions;
    @Autowired
    private CascadeNotifyPublisher publisher;
    @Autowired
    private SqlSessionTemplate sqlSession;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void usesLocalClientForDeviceAlarmAfterChannelEvents() {
        var platform = new CascadePlatformDTO();
        platform.setPlatformId(UniqueKeyFactory.serverId());
        platform.setLocalClientId(UniqueKeyFactory.deviceId());
        platform.setPlatformDomain("3402000000");
        platform.setPlatformIp("127.0.0.1");
        platform.setPlatformPort(19991);
        platform.setLocalIp("127.0.0.1");
        platform.setLocalPort(19992);
        var platformKey = platforms.add(platform);
        platforms.updateRegisterStatus(platformKey, 1);
        var savedPlatform = platforms.getById(platformKey);

        var channel = new CascadeChannelDTO();
        channel.setPlatformId(platform.getPlatformId());
        channel.setLocalDeviceId(UniqueKeyFactory.deviceId());
        jdbc.update("INSERT INTO tb_device (device_id, type, ip, port, server_ip) VALUES (?, 1, ?, 5060, ?)",
            channel.getLocalDeviceId(), "127.0.0.1", "cascade-test");
        channel.setLocalChannelId(UniqueKeyFactory.channelId());
        channel.setCascadeChannelId(UniqueKeyFactory.channelId());
        var savedChannel = channels.getById(channels.add(channel));

        // 同步调用桥接方法，在同一事务和线程中核对每次出站信令。
        var bridge = new CascadeEventBridge(publisher);
        var deviceId = channel.getLocalDeviceId();
        var alarm = new AlarmCreatedEvent(deviceId, Map.of("alarmPriority", "1"));
        try (var sender = mockStatic(ClientCommandSender.class)) {
            bridge.onAlarm(alarm);
            sender.verifyNoInteractions();

            var query = new DeviceAlarmQuery();
            query.setSn("105");
            new CascadeSubscribeHandler(subscriptions).onAlarmSubscribe(platform.getPlatformId(), 3600, query);
            var subscription = subscriptions.getByPlatformAndType(platform.getPlatformId(), SubType.ALARM);
            assertEquals(SubStatus.ACTIVE, subscription.getStatus());
            assertEquals(query.getSn(), subscription.getSn());

            bridge.onAlarm(new AlarmCreatedEvent(deviceId, Map.of("channelId", channel.getLocalChannelId())));
            assertSingleAlarm(sender, platform, channel.getCascadeChannelId(), query.getSn());

            var unmapped = UniqueKeyFactory.channelId();
            bridge.onAlarm(new AlarmCreatedEvent(deviceId, Map.of("channelId", unmapped)));
            sender.verifyNoInteractions();
            sqlSession.clearCache();
            assertNull(channels.getByPlatformAndChannel(platform.getPlatformId(), unmapped));

            bridge.onAlarm(alarm);
            assertSingleAlarm(sender, platform, platform.getLocalClientId(), query.getSn());

            sqlSession.clearCache();
            assertEquals(savedPlatform, platforms.getById(savedPlatform.getId()));
            assertEquals(savedChannel, channels.getById(savedChannel.getId()));
            assertEquals(subscription, subscriptions.getByPlatformAndType(platform.getPlatformId(), SubType.ALARM));
        }
    }

    private void assertSingleAlarm(MockedStatic<ClientCommandSender> sender, CascadePlatformDTO platform,
        String expectedDeviceId, String expectedSn) {
        var from = ArgumentCaptor.forClass(FromDevice.class);
        var to = ArgumentCaptor.forClass(ToDevice.class);
        var body = ArgumentCaptor.forClass(DeviceAlarmNotify.class);
        sender.verify(() -> ClientCommandSender.sendSubscribedAlarm(from.capture(), to.capture(), body.capture()));
        sender.verifyNoMoreInteractions();
        assertEquals(platform.getLocalClientId(), from.getValue().getUserId());
        assertEquals(platform.getLocalPort(), from.getValue().getPort());
        assertEquals(platform.getPlatformId(), to.getValue().getUserId());
        assertEquals(platform.getPlatformPort(), to.getValue().getPort());
        assertEquals(expectedSn, body.getValue().getSn());
        assertEquals(expectedDeviceId, body.getValue().getDeviceId());
        sender.clearInvocations();
    }
}
