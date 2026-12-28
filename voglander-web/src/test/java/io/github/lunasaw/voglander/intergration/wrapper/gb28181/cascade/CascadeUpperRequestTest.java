package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

import javax.sip.RequestEvent;

import gov.nist.javax.sip.message.MessageFactoryImpl;
import gov.nist.javax.sip.message.SIPRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier.VoglanderClientDeviceSupplier;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier.VoglanderServerDeviceSupplier;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;

class CascadeUpperRequestTest {
    private static final String PEER = "44010000002000000001";
    private static final String LOCAL = "34020000002000000001";
    private static final String ALIAS = "34020000001320000002";
    private static final String OTHER = "34020000001320000003";
    private static final String IP = "192.0.2.20";
    private final CascadePlatformManager platforms = mock(CascadePlatformManager.class);
    private final CascadeChannelManager channels = mock(CascadeChannelManager.class);
    private final CascadePlatformDTO upper = new CascadePlatformDTO();
    private final CascadeChannelDTO channel = new CascadeChannelDTO();
    private final CascadeInviteAuthorization auth = new CascadeInviteAuthorization(platforms, channels);
    private final VoglanderClientDeviceSupplier client = new VoglanderClientDeviceSupplier();
    private final VoglanderServerDeviceSupplier server = new VoglanderServerDeviceSupplier();
    private final VoglanderSipClientProperties defaults = new VoglanderSipClientProperties();

    @BeforeEach
    void setup() {
        upper.setId(1L);
        upper.setPlatformId(PEER);
        upper.setPlatformIp(IP);
        upper.setPlatformPort(5060);
        upper.setTransport("TCP");
        upper.setLocalClientId(LOCAL);
        upper.setLocalIp("192.0.2.30");
        upper.setLocalPort(19061);
        upper.setRegisterStatus(1);
        upper.setEnabled(1);
        channel.setPlatformId(PEER);
        channel.setCascadeChannelId(ALIAS);
        channel.setEnabled(1);
        when(platforms.getByPlatformId(PEER)).thenReturn(upper);
        when(channels.getByPlatformAndCascadeChannelId(PEER, ALIAS)).thenReturn(channel);
        setField(client, "clientProperties", defaults);
        setField(client, "cascadePlatformManager", platforms);
        setField(client, "cascadeInvites", auth);
        setField(client, "cascadeDevices", new CascadeDeviceSupplier());
        setField(server, "cascadeInvites", auth);
    }

    private RequestEvent event(String method, String command, String recipient, String target, String source) throws Exception {
        String root = command.equals("DeviceControl") ? "Control" : "Query";
        String xml = "<" + root + "><CmdType>" + command + "</CmdType><SN>7</SN><DeviceID>" + target
            + "</DeviceID></" + root + ">";
        String wire = method + " sip:" + recipient + "@192.0.2.30 SIP/2.0\r\n"
            + "Via: SIP/2.0/" + upper.getTransport() + " " + IP + ":5060;branch=z9hG4bK-scoped\r\n"
            + "From: <sip:" + PEER + "@" + IP + ">;tag=peer\r\n"
            + "To: <sip:" + recipient + "@192.0.2.30>\r\n"
            + "Call-ID: scoped\r\nCSeq: 1 " + method + "\r\nMax-Forwards: 70\r\n"
            + "Event: " + command + "\r\nExpires: 3600\r\nContent-Type: Application/MANSCDP+xml\r\nContent-Length: "
            + xml.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + xml;
        var request = (SIPRequest) new MessageFactoryImpl().createRequest(wire);
        request.setRemoteAddress(InetAddress.getByName(source));
        request.setRemotePort(5060);
        request.setPeerPacketSourceAddress(InetAddress.getByName(source));
        request.setPeerPacketSourcePort(5060);
        return new RequestEvent(this, null, null, request);
    }

    @ParameterizedTest
    @CsvSource({"MESSAGE,DeviceInfo","MESSAGE,Catalog","MESSAGE,DeviceStatus","SUBSCRIBE,Catalog",
        "SUBSCRIBE,MobilePosition","SUBSCRIBE,Alarm","SUBSCRIBE,PTZPosition"})
    void platformQueriesAndSubscriptionsUseTheRegisteredIdentity(String method, String command) throws Exception {
        for (var transport : new String[] {"TCP","UDP"}) {
            upper.setTransport(transport);
            var event = event(method, command, LOCAL, LOCAL, IP);
            assertTrue(client.checkDevice(event));
            assertEquals("MESSAGE".equals(method), server.isClientRequest(event));
            var from = client.getClientFromDevice(PEER);
            assertEquals(LOCAL, from.getUserId());
            assertEquals(19061, from.getPort());
            assertNotEquals(LOCAL, client.getClientFromDevice().getUserId());
            assertFalse(client.checkDevice(event(method, command, LOCAL, LOCAL, "192.0.2.99")));
        }
    }

    @Test
    void onlyTheMatchingDialogMayReleaseAnUpperStream() throws Exception {
        upper.setTransport("TCP");
        var bye = event("BYE", "Catalog", ALIAS, ALIAS, IP);
        assertTrue(server.isClientRequest(bye));
        assertFalse(client.acceptsBye(bye));
        var dialog = mock(javax.sip.Dialog.class);
        var request = (SIPRequest) bye.getRequest();
        request.getTo().setTag("local");
        when(dialog.getCallId()).thenReturn(request.getCallId());
        when(dialog.getLocalTag()).thenReturn("local");
        when(dialog.getRemoteTag()).thenReturn("peer");
        var inDialog = new RequestEvent(this, null, dialog, request);
        assertTrue(client.acceptsBye(inDialog));
        request.setRemoteAddress(InetAddress.getByName("192.0.2.99"));
        assertFalse(client.acceptsBye(inDialog));
        request.setRemoteAddress(InetAddress.getByName(IP));
        when(dialog.getRemoteTag()).thenReturn("different");
        assertFalse(client.acceptsBye(inDialog));
    }

    @Test
    void onlyAuthorizedAliasCanBeQueriedOrControlled() throws Exception {
        assertTrue(client.checkDevice(event("MESSAGE", "RecordInfo", ALIAS, ALIAS, IP)));
        assertTrue(client.checkDevice(event("MESSAGE", "DeviceControl", LOCAL, ALIAS, IP)));
        assertFalse(client.checkDevice(event("MESSAGE", "RecordInfo", OTHER, ALIAS, IP)));
        assertFalse(client.checkDevice(event("MESSAGE", "DeviceControl", LOCAL, OTHER, IP)));
        channel.setEnabled(0);
        assertFalse(client.checkDevice(event("MESSAGE", "DeviceControl", LOCAL, ALIAS, IP)));
    }

    @Test
    void earlyQueryWaitsOnlyForTheSameVerifiedRegistration() throws Exception {
        var scheduler = mock(CascadeClientScheduler.class);
        setField(auth, "scheduler", scheduler);
        upper.setRegisterStatus(2);
        var request = event("MESSAGE", "Catalog", LOCAL, LOCAL, IP);
        assertFalse(client.checkDevice(event("MESSAGE", "Catalog", LOCAL, LOCAL, "192.0.2.99")));
        verifyNoInteractions(scheduler);
        assertFalse(client.checkDevice(request));
        when(scheduler.awaitRegistration(upper)).thenAnswer(invocation -> {
            upper.setRegisterStatus(1);
            return true;
        });
        assertTrue(client.checkDevice(request));
        verify(scheduler, times(2)).awaitRegistration(upper);
    }

    @Test
    void inactiveUpperCannotFallBackEvenWhenTheGlobalIdMatches() throws Exception {
        defaults.setClientId(LOCAL);
        var event = event("MESSAGE", "DeviceInfo", LOCAL, LOCAL, IP);
        upper.setEnabled(0);
        assertFalse(client.checkDevice(event));
        upper.setEnabled(1);
        upper.setRegisterStatus(0);
        assertFalse(client.checkDevice(event));
        upper.setRegisterStatus(1);
        upper.setTransport("UDP");
        assertFalse(client.checkDevice(event));
    }
}
