package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.lunasaw.gb28181.common.entity.control.DeviceControlGuard;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlIFame;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlRecordCmd;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlTeleBoot;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategy;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerControlResultEvent;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sip.common.transmit.SipSender;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

class CascadeControlRelayTest {
    private static final String ALIAS = "34020000001320000011";
    private static final String OWNER = "34020000001320000012";
    private static final String REAL = "34020000001310000013";
    private static final String UPPER = "34020000002000000014";

    @ParameterizedTest
    @ValueSource(strings = {"TCP", "UDP"})
    void acknowledgesOnlyTheTargetAndActualSourceForThePendingSerial(String transport) {
        var cache = mock(DeviceSessionCache.class);
        var factory = mock(CommandStrategyFactory.class);
        var send = mock(CommandStrategy.class);
        var supplier = mock(ServerDeviceSupplier.class);
        var channels = mock(DeviceChannelManager.class);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("sessions", cache);
        beans.registerSingleton("strategies", factory);
        var commands = new CascadeChannelGuard(beans.getBeanProvider(DeviceSessionCache.class),
            beans.getBeanProvider(CommandStrategyFactory.class), supplier, channels);
        when(channels.getDtoByDeviceId(OWNER, REAL)).thenReturn(new DeviceChannelDTO());
        when(cache.getToDevice(OWNER)).thenReturn(ToDevice.getInstance(OWNER, "127.0.0.1", 20000, transport));
        when(factory.getStrategy("server", "MESSAGE")).thenReturn(send);
        when(send.execute(any())).thenAnswer(i -> {
            var body = (DeviceControlGuard) i.<CommandContext>getArgument(0).getBody();
            String sn = body.getSn();
            assertEquals(REAL, body.getDeviceId());
            assertEquals("SetGuard", body.getGuardCmd());
            commands.accept(new ServerControlResultEvent(OWNER, REAL, sn, "ERROR", transport, "127.0.0.2", 20000));
            commands.accept(new ServerControlResultEvent(OWNER, REAL, sn, "ERROR", transport, "127.0.0.1", 20001));
            commands.accept(new ServerControlResultEvent(OWNER, ALIAS, sn, "ERROR", transport, "127.0.0.1", 20000));
            commands.accept(new ServerControlResultEvent(ALIAS, REAL, sn, "ERROR", transport, "127.0.0.1", 20000));
            commands.accept(new ServerControlResultEvent(OWNER, REAL, "bad", "ERROR", transport, "127.0.0.1", 20000));
            commands.accept(new ServerControlResultEvent(OWNER, REAL, sn, "OK", transport, "127.0.0.1", 20000));
            return "transaction";
        });
        assertEquals(CascadeChannelGuard.Outcome.EXECUTED, commands.send(OWNER, REAL, true));
    }

    @Test
    void remapsOnlyApprovedCommandsAndDoesNotRewriteTheOriginal() {
        var record = new DeviceControlRecordCmd("DeviceControl", "77", ALIAS);
        record.setRecordCmd("Record");
        var lower = (DeviceControlRecordCmd) CascadeControlRelay.translate(record, REAL, "78");
        assertEquals(REAL, lower.getDeviceId());
        assertEquals("78", lower.getSn());
        assertEquals("Record", lower.getRecordCmd());
        assertEquals(ALIAS, record.getDeviceId());
        assertEquals("77", record.getSn());
        record.setRecordCmd("unknown");
        assertNull(CascadeControlRelay.translate(record, REAL, "79"));
        assertNull(CascadeControlRelay.translate(new DeviceControlTeleBoot(), REAL, "80"));
    }

    @Test
    void requiresBusinessSuccessAndRechecksMappingBeforeRestoringTheUpperSerial() {
        var commands = mock(CascadeChannelGuard.class);
        var platforms = mock(CascadePlatformManager.class);
        var channels = mock(CascadeChannelManager.class);
        var devices = mock(CascadeDeviceSupplier.class);
        var relay = new CascadeControlRelay(commands, platforms, channels, devices);
        var binding = new CascadeChannelDTO();
        binding.setLocalDeviceId(OWNER);
        binding.setLocalChannelId(REAL);
        binding.setEnabled(1);
        var upper = new CascadePlatformDTO();
        upper.setEnabled(1);
        upper.setRegisterStatus(1);
        var from = new FromDevice();
        var to = ToDevice.getInstance(UPPER, "127.0.0.1", 20100, "TCP");
        to.setCharset("UTF-8");
        when(devices.buildFromDevice(upper)).thenReturn(from);
        when(devices.buildToDevice(upper)).thenReturn(to);
        when(channels.findBindingForActiveUpper(UPPER, ALIAS)).thenReturn(binding);
        when(channels.forwardingTarget(binding)).thenReturn(DeviceAgreementEnum.GB28181_NVR);
        when(platforms.getByPlatformId(UPPER)).thenReturn(upper);
        when(commands.execute(eq(OWNER), eq(REAL), eq(true), any()))
            .thenReturn(CascadeChannelGuard.Outcome.UNCONFIRMED, CascadeChannelGuard.Outcome.EXECUTED);
        var guard = new DeviceControlGuard("DeviceControl", "42", ALIAS);
        guard.setGuardCmd("SetGuard");
        try (var sender = mockStatic(SipSender.class)) {
            relay.forward(UPPER, binding, guard);
            sender.verify(() -> SipSender.doMessageRequest(eq(from), eq(to), contains("<Result>ERROR</Result>"), isNull(), isNull()));
            relay.forward(UPPER, binding, guard);
            sender.verify(() -> SipSender.doMessageRequest(eq(from), eq(to), argThat(xml -> xml.contains("<Result>OK</Result>")
                && xml.contains("<SN>42</SN>") && xml.contains(ALIAS) && !xml.contains(REAL)), isNull(), isNull()));
            var frame = new DeviceControlIFame("DeviceControl", "44", ALIAS);
            frame.setIFameCmd("Send");
            relay.forward(UPPER, binding, frame);
            verify(commands).execute(eq(OWNER), eq(REAL), eq(false), any());
            when(channels.findBindingForActiveUpper(UPPER, ALIAS)).thenReturn(binding, null);
            relay.forward(UPPER, binding, guard);
            sender.verifyNoMoreInteractions();
        }
    }
}
