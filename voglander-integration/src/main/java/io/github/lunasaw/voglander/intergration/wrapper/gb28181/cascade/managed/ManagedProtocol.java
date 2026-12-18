package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class ManagedProtocol {
    private ManagedProtocol() {}
    public static final String PREFIX = "voglander.cascade.managed-media.";
    public static final String ENABLED = PREFIX + "enabled";
    public static final String UPPER = "UPPER";
    public static final String LOWER = "LOWER";
    public static final String TERMINAL = "TERMINAL_ABSENT";
    public static final String PRESENT = "PRESENT";
    public static final String UNKNOWN = "UNKNOWN";
    public static final String ROOT = "/internal/cascade/v1/attempts/";

    public static URI origin(String address) {
        URI uri = URI.create(address);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
            || uri.getRawFragment() != null || uri.getRawQuery() != null || !uri.getRawPath().isEmpty()) {
            throw new IllegalArgumentException("Expected absolute HTTPS origin");
        }
        return uri;
    }

    /** A challenge cannot be re-registered while its signed-in peer request is still fresh. */
    public static final class Challenges {
        private static final long SKEW = Duration.ofSeconds(15).toMillis();
        private static final int LIMIT = 8192;
        private final Map<UUID, Long> used = new HashMap<>();

        private long lastTime;

        public synchronized boolean accept(UUID nonce, long issued) {
            return accept(nonce, issued, System.currentTimeMillis());
        }

        public synchronized boolean accept(UUID nonce, long issued, long now) {
            if (now < lastTime || nonce == null || issued < now - SKEW || issued > now + SKEW) return false;
            lastTime = now;
            used.values().removeIf(expiry -> expiry < now);
            return used.size() < LIMIT && used.putIfAbsent(nonce, issued + SKEW) == null;
        }
    }
}
