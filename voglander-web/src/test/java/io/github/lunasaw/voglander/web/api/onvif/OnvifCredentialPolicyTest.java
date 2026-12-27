package io.github.lunasaw.voglander.web.api.onvif;

import static io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy.select;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

class OnvifCredentialPolicyTest {
    @Test
    void usesConfirmedManufacturerAndMostSpecificNetworkOnly() {
        var wider = new OnvifCredentialPolicy.Rule("network", OnvifCredentialPolicy.Range.parse("192.168.0.0/16"), "");
        var exact = new OnvifCredentialPolicy.Rule("site-vendor", OnvifCredentialPolicy.Range.parse("192.168.1.0/24"), "lab");
        assertEquals(exact, select(List.of(wider, exact), "192.168.1.7", " LAB ").orElseThrow());
        assertEquals(wider, select(List.of(wider, exact), "192.168.1.7", "").orElseThrow());
        assertTrue(select(List.of(wider, exact), "10.0.0.7", "lab").isEmpty());
        assertTrue(select(List.of(wider, exact, exact), "192.168.1.7", "lab").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> OnvifCredentialPolicy.Range.parse("192.168.1.7/24"));
    }

    @Test
    void authenticatesCiphertextAndBindsItToItsRule() throws Exception {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        var cipher = new OnvifCredentialCipher(Base64.getEncoder().encodeToString(key));
        String sample = java.util.UUID.randomUUID().toString();
        String first = cipher.encrypt("rule:one/password", sample);
        assertNotEquals(first, cipher.encrypt("rule:one/password", sample));
        assertEquals(sample, cipher.decrypt("rule:one/password", first));
        assertThrows(GeneralSecurityException.class, () -> cipher.decrypt("rule:two/password", first));
    }
}
