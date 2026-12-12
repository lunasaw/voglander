package io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

import javax.sip.header.AuthorizationHeader;
import javax.sip.message.Request;

import gov.nist.javax.sip.address.AddressFactoryImpl;
import gov.nist.javax.sip.header.HeaderFactoryImpl;
import gov.nist.javax.sip.message.SIPRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;

class VoglanderServerDeviceSupplierRegistrationTest {
    private static final String DEVICE = "34020000001320000190";
    private static final String REALM = "3402000000";
    private static final String URI = "sip:34020000002000000001@127.0.0.1:5060";
    private static final String NONCE = "synthetic-challenge";
    private static final String FIXTURE = "synthetic test fixture";

    @Test
    void acceptsTheConfiguredPassword() throws Exception {
        assertThat(supplier(true, FIXTURE).authenticate(DEVICE, register(FIXTURE))).isTrue();
    }

    @Test
    void matchesTheSimulatorTextFileNormalization() throws Exception {
        assertThat(supplier(true, " " + FIXTURE + "\n").authenticate(DEVICE, register(" " + FIXTURE))).isTrue();
    }

    @Test
    void deniesAnIncorrectPassword() throws Exception {
        assertThat(supplier(true, FIXTURE).authenticate(DEVICE, register("different synthetic fixture"))).isFalse();
    }

    @Test
    void deniesMissingOrBlankRequiredPassword() throws Exception {
        assertThat(supplier(true, null).authenticate(DEVICE, register(FIXTURE))).isFalse();
        assertThat(supplier(true, "").authenticate(DEVICE, register(FIXTURE))).isFalse();
        assertThat(supplier(true, " ").authenticate(DEVICE, register(FIXTURE))).isFalse();
    }

    @Test
    void aConfiguredPasswordCannotSilentlyFallBackToLegacyRegistration() throws Exception {
        assertThat(supplier(false, FIXTURE).authenticate(DEVICE, register("different synthetic fixture"))).isFalse();
    }

    @Test
    void deniesDigestForADifferentDeviceOrUri() throws Exception {
        SIPRequest request = register(FIXTURE);
        assertThat(supplier(true, FIXTURE).authenticate("34020000001320000191", request)).isFalse();
        request.setRequestURI(new AddressFactoryImpl().createURI("sip:34020000002000000002@127.0.0.1:5060"));
        assertThat(supplier(true, FIXTURE).authenticate(DEVICE, request)).isFalse();
    }

    @Test
    void deniesMissingAuthorizationOrUnexpectedRealm() throws Exception {
        SIPRequest request = register(FIXTURE);
        ((AuthorizationHeader)request.getHeader(AuthorizationHeader.NAME)).setRealm("different-realm");
        assertThat(supplier(true, FIXTURE).authenticate(DEVICE, request)).isFalse();
        request.removeHeader(AuthorizationHeader.NAME);
        assertThat(supplier(true, FIXTURE).authenticate(DEVICE, request)).isFalse();
    }

    @Test
    void leavesUnconfiguredLegacyStackUnchanged() throws Exception {
        assertThat(supplier(false, null).authenticate(DEVICE, register(FIXTURE))).isTrue();
    }

    @Test void acceptsLocalBuiltInSdkUsernameOnlyWithTheSameServerPasswordAndExpectedSource() throws Exception {
        var managed=supplier(true,FIXTURE);
        ReflectionTestUtils.setField(managed,"managedLocal",true);
        var client = new io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties();
        client.setClientId(DEVICE); client.setPort(5061);
        ReflectionTestUtils.setField(managed,"managedClient",client);
        var local=register(FIXTURE,"34020000002000000001");
        local.setRemoteAddress(java.net.InetAddress.getByName("127.0.0.1")); local.setRemotePort(5061);
        assertThat(managed.authenticate(DEVICE,local)).isTrue();
        assertThat(managed.authenticate("34020000001320000191",local)).isFalse();
        local.setRemotePort(5199);
        assertThat(managed.authenticate(DEVICE,local)).isFalse();
        local.setRemotePort(5061);
        local.setRemoteAddress(java.net.InetAddress.getByName("192.168.10.10"));
        assertThat(managed.authenticate(DEVICE,local)).isFalse();
        var wrong=register("not the server fixture","34020000002000000001");
        wrong.setRemoteAddress(java.net.InetAddress.getByName("127.0.0.1")); wrong.setRemotePort(5061);
        assertThat(managed.authenticate(DEVICE,wrong)).isFalse();
    }

    private static VoglanderServerDeviceSupplier supplier(boolean required, String password) {
        VoglanderSipServerProperties properties = new VoglanderSipServerProperties();
        Map<String, Object> settings = new HashMap<>();
        settings.put("sip.server.require-registration-password", required);
        if (password != null) {
            settings.put("sip.server.password", password);
        }
        new Binder(new MapConfigurationPropertySource(settings)).bind("sip.server", Bindable.ofInstance(properties));
        VoglanderServerDeviceSupplier supplier = new VoglanderServerDeviceSupplier();
        ReflectionTestUtils.setField(supplier, "serverProperties", properties);
        return supplier;
    }

    private static SIPRequest register(String fixture) throws Exception {
        return register(fixture, DEVICE);
    }

    private static SIPRequest register(String fixture, String username) throws Exception {
        var uri = new AddressFactoryImpl().createURI(URI);
        SIPRequest request = new SIPRequest();
        request.setMethod(Request.REGISTER);
        request.setRequestURI(uri);
        var authorization = new HeaderFactoryImpl().createAuthorizationHeader("Digest");
        authorization.setUsername(username);
        authorization.setRealm(REALM);
        authorization.setURI(uri);
        authorization.setNonce(NONCE);
        authorization.setAlgorithm("MD5");
        authorization.setResponse(md5(md5(username + ":" + REALM + ":" + fixture) + ":" + NONCE + ":" + md5("REGISTER:" + URI)));
        request.setHeader(authorization);
        return request;
    }

    private static String md5(String input) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(input.getBytes(StandardCharsets.UTF_8)));
    }
}
