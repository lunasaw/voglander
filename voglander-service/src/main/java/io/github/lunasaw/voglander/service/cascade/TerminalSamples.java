package io.github.lunasaw.voglander.service.cascade;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Successful paired observations are process-local. Never carry a first sample across a restart. */
final class TerminalSamples {
    private static final long MIN_GAP = Duration.ofSeconds(1).toNanos();
    private static final long EXPIRY = Duration.ofSeconds(30).toNanos();
    private record Sample(Object binding, long time) {}
    private final Map<UUID, Sample> first = new HashMap<>();

    synchronized boolean observe(UUID id, Object binding, long started, long now) {
        if (now - started < 0 || now - started > EXPIRY) {
            first.remove(id);
            return false;
        }
        Sample prior = first.get(id);
        if (prior == null || !prior.binding.equals(binding) || now - prior.time > EXPIRY || now - prior.time < 0) {
            first.put(id, new Sample(binding, now));
            return false;
        }
        if (started - prior.time < MIN_GAP) return false;
        first.remove(id);
        return true;
    }

    synchronized void invalidate(UUID id) {
        first.remove(id);
    }
}
