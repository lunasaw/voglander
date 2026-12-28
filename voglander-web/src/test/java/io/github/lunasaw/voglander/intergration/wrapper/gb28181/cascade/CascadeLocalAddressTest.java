package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import javax.sip.header.AuthorizationHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ViaHeader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import gov.nist.javax.sip.header.HeaderFactoryImpl;
import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;
import io.github.lunasaw.sip.common.transmit.request.RegisterRequestBuilder;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;

class CascadeLocalAddressTest {

    @Test
    void routesOnlyRemotePeersWithoutAUsableConfiguredAddress() {
        for (String invalid : new String[] {null, "", "127.0.0.1", "127.0.1.1", "localhost", "::1", "::", "0.0.0.0"}) {
            assertEquals("192.0.2.10", CascadeLocalAddress.resolve(invalid, "127.0.0.1", "192.0.2.1", peer -> {
                assertEquals("192.0.2.1", peer);
                return "192.0.2.10";
            }));
        }
        assertThrows(IllegalArgumentException.class,
            () -> CascadeLocalAddress.resolve(null, "0.0.0.0", "192.0.2.1", peer -> "127.0.0.1"));
    }

    @Test
    void keepsExplicitAddressesAndLocalSimulation() {
        assertEquals("198.51.100.7", CascadeLocalAddress.resolve("198.51.100.7", "192.0.2.3", "192.0.2.1",
            peer -> fail("explicit address must win")));
        assertEquals("127.0.0.1", CascadeLocalAddress.resolve(null, "192.0.2.3", "127.0.0.1",
            peer -> fail("local peer must not need a route")));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"login", " "})
    void localServerAcceptsTheConfiguredPrincipalOrLocalId(String login) throws Exception {
        var platform = new CascadePlatformDTO();
        platform.setLocalClientId("local");
        platform.setUsername(login);
        platform.setPassword("test-fixture");
        platform.setPlatformId("upper");
        platform.setPlatformIp("192.0.2.1");
        platform.setLocalIp("192.0.2.10");
        platform.setTransport("TCP");
        var supplier = new CascadeDeviceSupplier();
        var challenge = new HeaderFactoryImpl().createWWWAuthenticateHeader("Digest");
        challenge.setRealm("test.invalid");
        challenge.setNonce("test-nonce");
        challenge.setQop("auth");
        var request = new RegisterRequestBuilder().buildRegisterRequestWithAuth(supplier.buildFromDevice(platform),
            supplier.buildToDevice(platform), "fixture", 600, challenge);
        var auth = (AuthorizationHeader) request.getHeader(AuthorizationHeader.NAME);
        assertEquals(login == null || login.isBlank() ? "local" : login, auth.getUsername());
        assertTrue(DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(request, platform.getPassword()));
    }

    @Test
    void restoredPlatformUsesTheEffectiveAddressForViaFromAndContact() {
        var platform = new CascadePlatformDTO();
        platform.setLocalClientId("local");
        platform.setUsername("login");
        platform.setPlatformId("upper");
        platform.setPlatformIp("192.0.2.1");
        platform.setLocalIp("127.0.0.1");
        platform.setLocalPort(19061);
        var supplier = new CascadeDeviceSupplier();
        setField(supplier, "clientDomain", "192.0.2.10");
        var from = supplier.buildFromDevice(platform);
        assertEquals("login", from.getAuthenticationUsername());
        var request = new RegisterRequestBuilder().buildRegisterRequest(from, supplier.buildToDevice(platform), 3600, "fixture");
        ViaHeader via = (ViaHeader) request.getHeader(ViaHeader.NAME);
        assertEquals("192.0.2.10", via.getHost());
        assertEquals(19061, via.getPort());
        assertTrue(request.getHeader(ContactHeader.NAME).toString().contains("local@192.0.2.10:19061"));
        assertTrue(request.getHeader(FromHeader.NAME).toString().contains("local@192.0.2.10:19061"));
        assertEquals("127.0.0.1", platform.getLocalIp());
    }
}
