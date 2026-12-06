package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.Map;

import org.junit.jupiter.api.Test;

class CascadeRtpDestinationPolicyTest {
    @Test
    void onlySameSipPeerOrConfiguredMediaAddressForThatPlatform() throws Exception {
        CascadeRtpDestinationPolicy policy = new CascadeRtpDestinationPolicy();
        var peer = InetAddress.getByAddress(new byte[] {10, 1, 0, 2});
        assertTrue(policy.permits("upper", peer, "10.1.0.2"));
        assertFalse(policy.permits("upper", peer, "10.2.0.4"));

        policy.setAdaptedRtpDestinations(Map.of("upper", "10.2.0.4", "bad", "224.0.0.1"));
        assertTrue(policy.permits("upper", peer, "10.2.0.4"));
        assertFalse(policy.permits("unrelated", peer, "10.2.0.4"));
        assertFalse(policy.permits("unknown", null, "10.2.0.4"));
        assertFalse(policy.permits("upper", peer, "10.2.0.004"));
        assertFalse(policy.permits("upper", peer, "camera.example"));
        assertFalse(policy.permits("bad", peer, "224.0.0.1"));
    }
}
