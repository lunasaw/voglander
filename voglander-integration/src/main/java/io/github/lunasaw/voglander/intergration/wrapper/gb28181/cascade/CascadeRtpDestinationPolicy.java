package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.net.InetAddress;
import java.util.Map;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Exact, operator-configured RTP destinations for peers with separate SIP and media hosts. */
@Component
@ConfigurationProperties(prefix = "gateway.cascade")
@Getter
@Setter
public class CascadeRtpDestinationPolicy {
    private Map<String, String> adaptedRtpDestinations = Map.of();

    boolean permits(String platformId, InetAddress authenticatedSipPeer, String offeredIp) {
        if (authenticatedSipPeer == null || offeredIp == null || platformId == null) return false;
        // No DNS resolution, CIDR or derived route: allow only the authenticated peer's exact address
        // or an exact, statically declared alternative for this same registered platform.
        if (authenticatedSipPeer.getHostAddress().equals(offeredIp)) return true;
        if (!offeredIp.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
        String[] bytes = offeredIp.split("\\.");
        for (String octet : bytes) {
            if (Integer.parseInt(octet) > 255 || (octet.length() > 1 && octet.startsWith("0"))) return false;
        }
        int first = Integer.parseInt(bytes[0]);
        if (first == 0 || first >= 224) return false;
        return offeredIp.equals(adaptedRtpDestinations.get(platformId));
    }
}
