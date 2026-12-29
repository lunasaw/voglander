package io.github.lunasaw.voglander.service.vision.python;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/** Sliding one-minute restart budget keyed by a trusted plugin identity. */
final class PythonWorkerRestartBudget {
    private final int maxRestartsPerMinute;
    private final Map<String, Deque<Instant>> history = new HashMap<>();

    PythonWorkerRestartBudget(int maxRestartsPerMinute) {
        if (maxRestartsPerMinute <= 0) throw new IllegalArgumentException("maxRestartsPerMinute must be positive");
        this.maxRestartsPerMinute = maxRestartsPerMinute;
    }

    synchronized boolean tryAcquire(String key, Instant now) {
        if (key == null || key.isBlank() || now == null) throw new IllegalArgumentException("restart identity required");
        Deque<Instant> entries = history.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        Instant cutoff = now.minusSeconds(60);
        while (!entries.isEmpty() && !entries.peekFirst().isAfter(cutoff)) entries.removeFirst();
        if (entries.size() >= maxRestartsPerMinute) return false;
        entries.addLast(now);
        return true;
    }

    synchronized int count(String key, Instant now) {
        if (key == null || key.isBlank() || now == null) return 0;
        Deque<Instant> entries = history.get(key);
        if (entries == null) return 0;
        Instant cutoff = now.minusSeconds(60);
        while (!entries.isEmpty() && !entries.peekFirst().isAfter(cutoff)) entries.removeFirst();
        return entries.size();
    }
}
