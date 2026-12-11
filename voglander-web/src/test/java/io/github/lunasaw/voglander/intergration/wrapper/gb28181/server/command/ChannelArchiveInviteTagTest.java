package io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command;

import gov.nist.javax.sip.SipProviderImpl;
import gov.nist.javax.sip.header.To;
import io.github.lunasaw.sip.common.layer.SipLayer;
import javax.sip.SipFactory;
import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gbproxy.server.transmit.cmd.ServerCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier.VoglanderDeviceSessionCache;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier.VoglanderServerDeviceSupplier;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import org.springframework.test.util.ReflectionTestUtils;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import javax.sip.header.ToHeader;
import javax.sip.message.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChannelArchiveInviteTagTest {
    @Test
    void initialPlaybackInviteLeavesRemoteTagForDeviceResponse() throws Exception {
        String device = "34020000001320000001";
        String channel = "34020000001310000001";
        var stored = new DeviceDTO();
        stored.setDeviceId(device);
        stored.setIp("127.0.0.1");
        stored.setPort(15061);
        var manager = mock(DeviceManager.class);
        when(manager.getDtoByDeviceId(device)).thenReturn(stored);
        var supplier = new VoglanderServerDeviceSupplier();
        ReflectionTestUtils.setField(supplier, "deviceManager", manager);
        supplier.setServerFromDevice(FromDevice.getInstance("34020000002000000001", "127.0.0.1", 15060));
        var sessions = new VoglanderDeviceSessionCache(supplier);
        var sender = mock(ServerCommandSender.class);
        var archive = new ChannelArchiveCommand(sender, supplier, sessions);
        var provider = mock(SipProviderImpl.class);
        when(provider.getNewCallId()).thenReturn(SipFactory.getInstance().createHeaderFactory()
            .createCallIdHeader("fixture@localhost"));
        try (var layer = mockStatic(SipLayer.class)) {
            layer.when(SipLayer::getUdpSipProvider).thenReturn(provider);
            archive.invite(device, channel, "127.0.0.1", 31060, StreamModeEnum.UDP,
                "2025-10-09T08:53:20", "2025-10-09T08:53:24");

            var captured = ArgumentCaptor.forClass(CommandContext.class);
            verify(sender).send(captured.capture());
            var command = captured.getValue();
            var fresh = sessions.getToDevice(device);
            assertNotSame(fresh, command.getToDevice());
            assertEquals(device, fresh.getUserId());
            assertEquals(channel, command.getToDevice().getUserId());
            var invite = (SIPRequest) SipRequestBuilderFactory.createInviteRequest(
                command.getFromDevice(), command.getToDevice(), command.getContent(), null, "fixture@localhost");
            assertNull(((ToHeader) invite.getHeader(ToHeader.NAME)).getTag());

            var response = SipRequestUtils.createResponse(Response.OK, invite);
            var responseTo = (To) response.getHeader(ToHeader.NAME);
            responseTo.setTag("device-response");
            var ack = invite.createAckRequest(responseTo);
            assertEquals("device-response", ((ToHeader) ack.getHeader(ToHeader.NAME)).getTag());
        }
    }
}
