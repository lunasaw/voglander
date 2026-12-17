package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.MessageFactoryImpl;
import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CascadeSipPeerCompatibilityTest {
    private static final String UPPER = "34020000002000000001";
    private static final String OTHER_UPPER = "34020000002000000002";
    private static final String CHANNEL = "34020000001310000001";
    private static final String ADDRESS = "127.0.0.1";
    private static final String NAT_ADDRESS = "127.0.0.2";
    private static final int REGISTRATION_PORT = 5060;
    private static final int NAT_PORT = 15060;
    private static final String ENDPOINT = "gateway.cascade.udp-inbound-endpoints[" + UPPER + "].";
    private final CascadePlatformDTO platform = platform(UPPER);
    private final CascadePlatformDTO otherPlatform = platform(OTHER_UPPER);
    private final CascadePlatformManager platforms = mock(CascadePlatformManager.class);
    private final CascadeChannelManager channels = mock(CascadeChannelManager.class);
    private final CascadeChannelDTO channel = new CascadeChannelDTO();

    @Test
    void defaultUdpKeepsRegisteredEndpointAndLegacyPortTranslation() throws Exception {
        register();
        var guard = new CascadeInviteAuthorization(platforms, channels);
        assertTrue(guard.verifiedUpper(udp(UPPER, ADDRESS, REGISTRATION_PORT, REGISTRATION_PORT)));
        assertTrue(guard.verifiedUpper(udp(UPPER, ADDRESS, NAT_PORT, REGISTRATION_PORT)));
        assertTrue(guard.verifiedUpper(udp(UPPER, ADDRESS, REGISTRATION_PORT, NAT_PORT)));
        assertFalse(guard.verifiedUpper(udp(UPPER, ADDRESS, NAT_PORT, NAT_PORT)));
        assertFalse(guard.verifiedUpper(udp(UPPER, NAT_ADDRESS, NAT_PORT, REGISTRATION_PORT)));
    }

    @Test
    void explicitUdpEndpointUsesObservedAddressAndPortAndKeepsOutboundTarget() throws Exception {
        register();
        var inbound = udp(UPPER, NAT_ADDRESS, NAT_PORT, NAT_PORT);
        var oldInbound = udp(UPPER, ADDRESS, REGISTRATION_PORT, REGISTRATION_PORT);
        var anotherSourcePort = udp(UPPER, NAT_ADDRESS, NAT_PORT + 1, NAT_PORT);
        var otherUpper = udp(OTHER_UPPER, ADDRESS, REGISTRATION_PORT, REGISTRATION_PORT);
        context(ENDPOINT + "ip=" + NAT_ADDRESS, ENDPOINT + "port=" + NAT_PORT).run(context -> {
            assertNull(context.getStartupFailure());
            var guard = context.getBean(CascadeInviteAuthorization.class);
            assertTrue(guard.verifiedUpper(inbound));
            assertSame(channel, guard.allowedChannel(inbound));
            assertFalse(guard.verifiedUpper(oldInbound));
            assertFalse(guard.verifiedUpper(anotherSourcePort));
            assertTrue(guard.verifiedUpper(otherUpper));

            var outbound = new CascadeDeviceSupplier().buildToDevice(platform);
            assertEquals(ADDRESS, outbound.getIp());
            assertEquals(REGISTRATION_PORT, outbound.getPort());

            channel.setEnabled(0);
            assertNull(guard.allowedChannel(inbound));
            channel.setEnabled(1);
            platform.setRegisterStatus(0);
            assertFalse(guard.verifiedUpper(inbound));
            platform.setRegisterStatus(1);
            platform.setEnabled(0);
            assertFalse(guard.verifiedUpper(inbound));
        });
    }

    @Test
    void portOnlyEndpointUsesRegisteredAddressAndRejectsMissingPacketMetadata() throws Exception {
        register();
        var inbound = udp(UPPER, ADDRESS, NAT_PORT, REGISTRATION_PORT);
        var otherAddress = udp(UPPER, NAT_ADDRESS, NAT_PORT, REGISTRATION_PORT);
        var missingAddress = udp(UPPER, ADDRESS, NAT_PORT, REGISTRATION_PORT);
        missingAddress.setPeerPacketSourceAddress(null);
        var missingPort = udp(UPPER, ADDRESS, 0, REGISTRATION_PORT);
        var defaults = new CascadeInviteAuthorization(platforms, channels);
        assertFalse(defaults.verifiedUpper(missingAddress));
        assertFalse(defaults.verifiedUpper(missingPort));

        context(ENDPOINT + "port=" + NAT_PORT).run(context -> {
            assertNull(context.getStartupFailure());
            var guard = context.getBean(CascadeInviteAuthorization.class);
            assertTrue(guard.verifiedUpper(inbound));
            assertFalse(guard.verifiedUpper(otherAddress));
            assertFalse(guard.verifiedUpper(missingAddress));
            assertFalse(guard.verifiedUpper(missingPort));
        });
    }

    @Test
    void explicitEndpointWithMissingPortDoesNotFallBackToDefault() throws Exception {
        register();
        var request = udp(UPPER, ADDRESS, REGISTRATION_PORT, REGISTRATION_PORT);
        context(ENDPOINT + "ip=" + ADDRESS).run(context -> {
            assertNull(context.getStartupFailure());
            assertFalse(context.getBean(CascadeInviteAuthorization.class).verifiedUpper(request));
        });
    }

    @Test
    void confirmedDialogKeepsPortFlexibilityAndTcpKeepsAddressCheck() throws Exception {
        register();
        var dialogRequest = request("INFO", "UDP", UPPER, ADDRESS, NAT_PORT, NAT_PORT);
        var defaults = new CascadeInviteAuthorization(platforms, channels);
        assertSame(channel, defaults.allowedDialogChannel(dialogRequest));
        assertNull(defaults.allowedChannel(dialogRequest));
        var natDialog = request("INFO", "UDP", UPPER, NAT_ADDRESS, NAT_PORT + 1, NAT_PORT + 1);
        var tcp = request("INVITE", "TCP", UPPER, ADDRESS, 0, NAT_PORT);
        var otherTcp = request("INVITE", "TCP", UPPER, NAT_ADDRESS, 0, NAT_PORT);

        context(ENDPOINT + "ip=" + NAT_ADDRESS, ENDPOINT + "port=" + NAT_PORT).run(context -> {
            assertNull(context.getStartupFailure());
            var guard = context.getBean(CascadeInviteAuthorization.class);
            assertSame(channel, guard.allowedDialogChannel(natDialog));
            assertNull(guard.allowedChannel(natDialog));
            assertNull(guard.allowedDialogChannel(dialogRequest));

            platform.setTransport("TCP");
            assertSame(channel, guard.allowedChannel(tcp));
            assertNull(guard.allowedChannel(otherTcp));
        });
    }

    private ApplicationContextRunner context(String... properties) {
        return new ApplicationContextRunner().withUserConfiguration(SettingSupport.class)
            .withBean(CascadeInviteAuthorization.class)
            .withInitializer(context -> {
                context.getBeanFactory().registerSingleton("platforms", platforms);
                context.getBeanFactory().registerSingleton("channels", channels);
            })
            .withPropertyValues(properties);
    }

    private void register() {
        when(platforms.getByPlatformId(UPPER)).thenReturn(platform);
        when(platforms.getByPlatformId(OTHER_UPPER)).thenReturn(otherPlatform);
        channel.setEnabled(1);
        when(channels.getByPlatformAndCascadeChannelId(UPPER, CHANNEL)).thenReturn(channel);
    }

    private static CascadePlatformDTO platform(String id) {
        var result = new CascadePlatformDTO();
        result.setPlatformId(id);
        result.setEnabled(1);
        result.setRegisterStatus(1);
        result.setPlatformIp(ADDRESS);
        result.setPlatformPort(REGISTRATION_PORT);
        result.setTransport("UDP");
        return result;
    }

    private static SIPRequest udp(String upper, String actualIp, int sourcePort, int viaPort) throws Exception {
        return request("MESSAGE", "UDP", upper, actualIp, sourcePort, viaPort);
    }

    private static SIPRequest request(String method, String transport, String upper, String actualIp, int sourcePort, int viaPort)
        throws Exception {
        String wire = method + " sip:" + CHANNEL + "@127.0.0.1 SIP/2.0\r\n"
            + "Via: SIP/2.0/" + transport + " 127.0.0.1:" + viaPort + ";branch=z9hG4bK-test\r\n"
            + "From: <sip:" + upper + "@127.0.0.1>;tag=peer\r\n"
            + "To: <sip:" + CHANNEL + "@127.0.0.1>\r\n"
            + "Call-ID: cascade-peer-compatibility\r\nCSeq: 1 " + method + "\r\nMax-Forwards: 70\r\n"
            + "Content-Length: 0\r\n\r\n";
        var request = (SIPRequest) new MessageFactoryImpl().createRequest(wire);
        var peer = InetAddress.getByName(actualIp);
        request.setRemoteAddress(peer);
        request.setRemotePort(viaPort);
        if ("UDP".equals(transport)) {
            request.setPeerPacketSourceAddress(peer);
            request.setPeerPacketSourcePort(sourcePort);
        }
        return request;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties
    static class SettingSupport {}
}
