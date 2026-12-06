package io.github.lunasaw.voglander.service.login;

import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

/** Advisory, process-local throttle. Only reduces automatic discovery; never rejects a registration. */
final class RegistrationDiscoveryGate {
    record Peer(String ip, Integer port, String server, String transport) {
        boolean valid() {
            return ip != null && !ip.isBlank() && port != null && port > 0 && port <= 65535
                && server != null && !server.isBlank() && transport != null && !transport.isBlank();
        }
    }
    private record Seen(Peer peer, long markNanos) {}
    private final int capacity;
    private final LinkedHashMap<String, Seen> recent = new LinkedHashMap<>(32, .75f, true);

    RegistrationDiscoveryGate(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
    }

    synchronized boolean isRecent(String key, Peer peer, long now, long minMs) {
        if (minMs <= 0 || !peer.valid()) return false;
        var prev = recent.get(key);
        if (prev == null || !peer.equals(prev.peer())) return false;
        long elapsed = now - prev.markNanos();
        return elapsed >= 0 && elapsed < TimeUnit.MILLISECONDS.toNanos(Math.min(minMs, 3_600_000));
    }

    synchronized void mark(String key, Peer peer, long now) {
        if (key == null || !peer.valid()) return;
        recent.put(key, new Seen(peer, now));
        if (recent.size() > capacity) recent.remove(recent.keySet().iterator().next());
    }

    synchronized void remove(String key) { recent.remove(key); }
}
