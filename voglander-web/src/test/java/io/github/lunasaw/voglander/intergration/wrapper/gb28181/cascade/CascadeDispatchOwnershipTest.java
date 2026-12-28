package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.MessageFactoryImpl;
import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import io.github.lunasaw.gb28181.common.entity.enums.InviteSessionNameEnum;
import io.github.lunasaw.gb28181.common.entity.sdp.GbSessionDescription;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientByeEvent;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientInviteEvent;
import io.github.lunasaw.gbproxy.client.transmit.request.message.ClientMessageRequestProcessor;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.control.DeviceControlMessageHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.RecordInfoQueryMessageClientHandler;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.transmit.ResponseCmd;
import io.github.lunasaw.sip.common.transmit.event.message.MessageHandler;
import io.github.lunasaw.sip.common.transmit.event.request.SipRequestProcessorAbstract;
import io.github.lunasaw.sip.common.transmit.SipTransactionRegistry;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ptz.VoglanderServerPtzCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sip.RequestEvent;
import javax.sip.ServerTransaction;
import javax.sip.message.Response;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;

class CascadeDispatchOwnershipTest {
    private static final String UPPER = "34020000002000000001";
    private static final String ALIAS = "34020000001310000001";
    private static final String CLIENT = "34020000001320000001";
    private static final String LOCAL = "onvif-legacy";
    private final CascadePlatformManager platforms = mock(CascadePlatformManager.class);
    private final CascadeChannelManager channels = mock(CascadeChannelManager.class);
    private final CascadeInviteAuthorization authorization = new CascadeInviteAuthorization(platforms, channels);

    @Test
    void ptzRejectsForgedPeerAndUnclassifiedTargetBeforeUsingRegisteredAdapter() throws Exception {
        var channel = binding(LOCAL);
        registerUpper();
        when(channels.getByPlatformAndCascadeChannelId(UPPER, ALIAS)).thenReturn(channel);
        when(channels.forwardingTarget(channel)).thenReturn(null, DeviceAgreementEnum.ONVIF_IPC, DeviceAgreementEnum.ONVIF_IPC);
        var adapter = mock(CascadeOnvifPtz.class);
        var nativePtz = mock(VoglanderServerPtzCommand.class);
        var observer = new CascadePtzControlObserver(authorization,
            adapter, nativePtz, platforms, mock(CascadeDeviceSupplier.class));
        String hex = new PTZInstructionFormat(1, (byte) 0, (byte) 0, (byte) 0, (byte) 0).toHexString();
        String control = "<Control><CmdType>DeviceControl</CmdType><DeviceID>" + ALIAS + "</DeviceID><PTZCmd>"
            + hex + "</PTZCmd></Control>";
        var tx = mock(ServerTransaction.class);
        try {
            observer.process(event("MESSAGE", CLIENT, 6500, control), tx);
            verifyNoInteractions(channels, adapter, nativePtz);
            observer.process(event("MESSAGE", CLIENT, 5060, control), tx);
            verifyNoInteractions(adapter, nativePtz);
            observer.process(event("MESSAGE", CLIENT, 5060, control), tx);
            verify(adapter, timeout(2000)).execute(channel, new CascadeOnvifPtz.Motion(true, 0, 0, 0));
            verifyNoInteractions(nativePtz);
        } finally {
            observer.shutdown();
        }
    }

    @Test
    void inviteRejectsUnclassifiedTargetsAndByeReleasesExactAdapterSourceOnce() throws Exception {
        var channel = binding(LOCAL);
        registerUpper();
        when(channels.getByPlatformAndCascadeChannelId(UPPER, ALIAS)).thenReturn(channel);
        when(channels.forwardingTarget(channel)).thenReturn(null, DeviceAgreementEnum.ONVIF_IPC);
        var downstream = mock(VoglanderServerMediaCommand.class);
        var listener = new CascadeMediaInviteListener(channels, downstream);
        var source = mock(CascadeLiveSource.class);
        var release = mock(Runnable.class);
        var stream = new CascadeLiveSource.Stream("127.0.0.1", "", "vhost", "app", "stream", release);
        when(source.supports(3, LOCAL)).thenReturn(true);
        when(source.acquire(channel)).thenReturn(stream);
        var rtp = mock(CascadeRtpDestinationPolicy.class);
        when(rtp.permits(UPPER, InetAddress.getByName("127.0.0.1"), "127.0.0.1")).thenReturn(true);
        ReflectionTestUtils.setField(listener, "sipClient", new io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties());
        ReflectionTestUtils.setField(listener, "inviteAuthorization", authorization);
        ReflectionTestUtils.setField(listener, "rtpDestinations", rtp);
        ReflectionTestUtils.setField(listener, "liveSources", List.of(source));
        var inbound = event("INVITE", ALIAS, 5060, "");
        var tx = mock(ServerTransaction.class);
        var context = mock(SipTransactionRegistry.TransactionContextInfo.class);
        when(context.getOriginalEvent()).thenReturn(inbound);
        when(context.getServerTransaction()).thenReturn(tx);
        var sdp = mock(GbSessionDescription.class);
        when(sdp.getPort()).thenReturn(30000);
        when(sdp.getAddress()).thenReturn("127.0.0.1");
        when(sdp.getSsrc()).thenReturn("1");
        when(sdp.getSessionType()).thenReturn(InviteSessionNameEnum.PLAY);
        var invite = new ClientInviteEvent(this, "cascade-call", ALIAS, sdp, "ctx");

        try (var transactions = mockStatic(SipTransactionRegistry.class);
             var replies = mockStatic(ResponseCmd.class);
             var relay = mockStatic(CascadeRtpRelay.class)) {
            transactions.when(() -> SipTransactionRegistry.getContext("ctx")).thenReturn(context);
            var okay = mock(ResponseCmd.SipResponseBuilder.class, RETURNS_SELF);
            replies.when(() -> ResponseCmd.response(Response.OK)).thenReturn(okay);
            relay.when(() -> CascadeRtpRelay.start(stream, "127.0.0.1", 30000, "0000000001")).thenReturn(30002);
            listener.onInvite(invite);
            replies.verify(() -> ResponseCmd.sendResponse(Response.NOT_ACCEPTABLE_HERE, inbound, tx));
            verifyNoInteractions(source, downstream);

            listener.onInvite(invite);
            listener.onInvite(invite);
            verify(source).acquire(channel);
            verify(okay).send();
            assertNull(listener.archiveForControl("cascade-call", UPPER, channel));
            var bye = new ClientByeEvent(this, "cascade-call", 200);
            listener.onBye(bye);
            listener.onBye(bye);
            relay.verify(() -> CascadeRtpRelay.stop(stream, "0000000001"));
            verify(release).run();
            verifyNoInteractions(downstream);
        }
    }

    @Test
    void sdkMessageEntryKeepsAckAndLabDispatchAndRejectsUnverifiedUpper() throws Exception {
        registerUpper();
        var query = spy(new RecordInfoQueryMessageClientHandler(mock(ApplicationEventPublisher.class)));
        var control = spy(new DeviceControlMessageHandler(mock(ApplicationEventPublisher.class)));
        doNothing().when(query).handForEvt(any());
        doNothing().when(control).handForEvt(any());
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("authorization", authorization);
        var guard = beans.getBeanProvider(CascadeInviteAuthorization.class);
        var postProcessor = CascadeDeviceMessageAuthorization.cascadePeerMessageHandlers(guard);
        var registry = SipRequestProcessorAbstract.MESSAGE_HANDLER_CMD_MAP;
        var saved = new HashMap<String, Map<String, MessageHandler>>();
        saved.put("Query", registry.containsKey("Query") ? new HashMap<>(registry.get("Query")) : null);
        saved.put("Control", registry.containsKey("Control") ? new HashMap<>(registry.get("Control")) : null);
        try (var responses = mockStatic(ResponseCmd.class)) {
            postProcessor.postProcessAfterInitialization(query, "recordInfoQueryMessageClientHandler");
            postProcessor.postProcessAfterInitialization(control, "deviceControlMessageHandler");
            var processor = new ClientMessageRequestProcessor();
            var endpoint = new FromDevice();
            var transaction = mock(ServerTransaction.class);
            String queryXml = "<Query><CmdType>RecordInfo</CmdType><DeviceID>" + ALIAS + "</DeviceID></Query>";
            String controlXml = "<Control><CmdType>DeviceControl</CmdType><DeviceID>" + ALIAS
                + "</DeviceID><GuardCmd>SetGuard</GuardCmd></Control>";
            var establishedQuery = event("MESSAGE", CLIENT, 5060, queryXml);
            var impersonatedQuery = event("MESSAGE", CLIENT, 6500, queryXml);
            var establishedControl = event("MESSAGE", CLIENT, 5060, controlXml);
            var impersonatedControl = event("MESSAGE", CLIENT, 6500, controlXml);
            var lab = event("MESSAGE", CLIENT, "34020000002000000002", 6501, queryXml);
            for (var inbound : List.of(establishedQuery, impersonatedQuery, establishedControl, impersonatedControl, lab)) {
                processor.doMessageHandForEvt(inbound, endpoint, transaction);
                responses.verify(() -> ResponseCmd.sendResponse(Response.OK, "OK", inbound, transaction));
            }
            responses.verifyNoMoreInteractions();
            verify(query).handForEvt(establishedQuery);
            verify(query).handForEvt(lab);
            verify(query, never()).handForEvt(impersonatedQuery);
            verify(control).handForEvt(establishedControl);
            verify(control, never()).handForEvt(impersonatedControl);
        } finally {
            saved.forEach((key, value) -> {
                if (value == null) registry.remove(key);
                else registry.put(key, value);
            });
        }
    }

    private void registerUpper() {
        var upper = new CascadePlatformDTO();
        upper.setPlatformId(UPPER);
        upper.setLocalClientId(CLIENT);
        upper.setEnabled(1);
        upper.setRegisterStatus(1);
        upper.setPlatformIp("127.0.0.1");
        upper.setPlatformPort(5060);
        upper.setTransport("UDP");
        when(platforms.getByPlatformId(UPPER)).thenReturn(upper);
    }

    private static CascadeChannelDTO binding(String local) {
        var binding = new CascadeChannelDTO();
        binding.setPlatformId(UPPER);
        binding.setLocalDeviceId(local);
        binding.setLocalChannelId(local);
        binding.setCascadeChannelId(ALIAS);
        binding.setEnabled(1);
        return binding;
    }

    private static RequestEvent event(String method, String user, int port, String content) throws Exception {
        return event(method, user, UPPER, port, content);
    }

    private static RequestEvent event(String method, String user, String upper, int port, String content) throws Exception {
        String wire = method + " sip:" + user + "@127.0.0.1 SIP/2.0\r\n"
            + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-test\r\n"
            + "From: <sip:" + upper + "@127.0.0.1>;tag=peer\r\n"
            + "To: <sip:" + user + "@127.0.0.1>\r\n"
            + "Call-ID: cascade-call\r\nCSeq: 1 " + method + "\r\nMax-Forwards: 70\r\n"
            + "Content-Type: Application/MANSCDP+xml\r\nContent-Length: "
            + content.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + content;
        var request = (SIPRequest) new MessageFactoryImpl().createRequest(wire);
        var peer = InetAddress.getByName("127.0.0.1");
        request.setRemoteAddress(peer);
        request.setRemotePort(port);
        request.setPeerPacketSourceAddress(peer);
        request.setPeerPacketSourcePort(port);
        return new RequestEvent(new Object(), null, null, request);
    }
}
