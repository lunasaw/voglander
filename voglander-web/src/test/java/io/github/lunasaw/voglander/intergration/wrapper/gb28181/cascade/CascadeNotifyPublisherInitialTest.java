package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import io.github.lunasaw.gb28181.common.entity.response.DeviceResponse;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeDeviceSupplier;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.CascadeSubscribeManager;

@ExtendWith(MockitoExtension.class)
class CascadeNotifyPublisherInitialTest {

    @Mock CascadeSubscribeManager subscriptions;
    @Mock CascadePlatformManager platforms;
    @Mock CascadeChannelManager channels;
    @Mock CascadeDeviceSupplier devices;

    @InjectMocks CascadeNotifyPublisher publisher;

    @Test
    void catalogSubscriptionStartsWithFullEnabledSnapshot() {
        var platform = new CascadePlatformDTO();
        platform.setPlatformId("UPPER");
        platform.setLocalClientId("LOCAL");
        platform.setEnabled(1);
        platform.setRegisterStatus(1);
        when(platforms.getByPlatformId("UPPER")).thenReturn(platform);

        var from = new FromDevice();
        from.setUserId("LOCAL");
        var to = new ToDevice();
        to.setUserId("UPPER");
        when(devices.buildFromDevice(platform)).thenReturn(from);
        when(devices.buildToDevice(platform)).thenReturn(to);

        var channel = new CascadeChannelDTO();
        channel.setPlatformId("UPPER");
        channel.setLocalDeviceId("D4");
        channel.setLocalChannelId("C1");
        channel.setCascadeChannelId("34020000001310000108");
        channel.setCascadeName("D4-C1");
        channel.setEnabled(1);
        when(channels.listByPlatformId("UPPER")).thenReturn(List.of(channel));

        try (MockedStatic<ClientCommandSender> sender = mockStatic(ClientCommandSender.class)) {
            publisher.initial("UPPER", SubType.CATALOG, "9");

            sender.verify(() -> ClientCommandSender.sendSubscribedCatalogSnapshot(
                any(FromDevice.class), any(ToDevice.class), eq("9"),
                argThat((DeviceResponse response) -> response.getSumNum() == 1
                    && response.getDeviceItemList().size() == 1
                    && "34020000001310000108".equals(response.getDeviceItemList().get(0).getDeviceId())
                    && "ON".equals(response.getDeviceItemList().get(0).getStatus()))));
        }
    }
}
