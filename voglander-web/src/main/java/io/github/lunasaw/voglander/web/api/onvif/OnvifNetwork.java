package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Explicit operator-managed network boundary for camera-facing requests. */
@Component
public class OnvifNetwork {
    private final List<Subnet> legacy;
    private final OnvifNetworkSettings settings;

    @Autowired
    OnvifNetwork(OnvifNetworkSettings settings) {
        this.settings = settings;
        this.legacy = List.of();
    }

    OnvifNetwork(String ranges) {
        settings = null;
        legacy = Arrays.stream(ranges.split(",")).map(String::trim).filter(s -> !s.isEmpty()).map(Subnet::parse).toList();
    }

    boolean enabled() {
        return !allowed().isEmpty();
    }

    boolean canDiscover() {
        return settings != null && settings.read().discoveryEnabled();
    }

    private List<Subnet> allowed() {
        return settings == null ? legacy : settings.read().allowedSubnets().stream().map(Subnet::parse).toList();
    }

    boolean permitsCredentialRange(OnvifCredentialPolicy.Range range) {
        return allowed().stream().anyMatch(subnet -> (range.base() & subnet.mask()) == subnet.start()
            && (range.mask() & subnet.mask()) == subnet.mask());
    }

    URI device(String value) {
        URI endpoint = parseUri(value);
        if (!isHttp(endpoint.getScheme()) || !Subnet.isAllowedHost(endpoint.getHost(), allowed())
            || endpoint.getUserInfo() != null || endpoint.getFragment() != null || endpoint.getPort() == 0 || endpoint.getPort() > 65535) {
            throw denied();
        }
        return endpoint.normalize();
    }

    URI media(URI device, String value) {
        URI target = device(value);
        // ONVIF GetServices is supplied by the camera; do not follow a different host or downgrade HTTPS.
        if (!target.getHost().equals(device.getHost()) || ("https".equals(device.getScheme()) && !"https".equals(target.getScheme()))) {
            throw denied();
        }
        return target;
    }

    URI rtsp(URI device, String value) {
        URI target = parseUri(value);
        if (!"rtsp".equals(target.getScheme()) || !Subnet.isAllowedHost(target.getHost(), allowed())
            || !target.getHost().equals(device.getHost())
            || target.getUserInfo() != null || target.getFragment() != null || target.getPort() == 0 || target.getPort() > 65535) {
            throw denied();
        }
        return target;
    }

    private static boolean isHttp(String scheme) {
        return "http".equals(scheme) || "https".equals(scheme);
    }

    private static URI parseUri(String value) {
        if (value == null || value.length() > 512) throw denied();
        try {
            return URI.create(value.strip());
        } catch (IllegalArgumentException ex) {
            throw denied();
        }
    }

    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备地址不在允许网段，或设备返回了不安全的服务地址");
    }

    record Subnet(long start, long mask) {
        static Subnet parse(String value) {
            String[] parts = value.split("/", -1);
            long address = address(parts[0]);
            int bits = parts.length == 1 ? 32 : Integer.parseInt(parts[1]);
            if (parts.length > 2 || address < 0 || bits < 8 || bits > 32) {
                throw new IllegalArgumentException("Invalid ONVIF IPv4 subnet");
            }
            long mask = (0xffffffffL << (32 - bits)) & 0xffffffffL;
            return new Subnet(address & mask, mask);
        }

        static long address(String host) {
            if (host == null || !host.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}")) return -1;
            long result = 0;
            for (String item : host.split("\\.")) {
                int n = Integer.parseInt(item);
                if (n > 255) return -1;
                result = (result << 8) | n;
            }
            return result;
        }

        static boolean isAllowedHost(String host, List<Subnet> subnets) {
            long address = address(host);
            // Never allow link-local/cloud metadata, multicast or special-use 0/8.
            if (address < 0 || (address >>> 24) == 0 || (address >>> 24) >= 224 || (address >>> 16) == 0xa9fe) return false;
            return subnets.stream().anyMatch(subnet -> (address & subnet.mask) == subnet.start);
        }
    }
}
