package io.github.lunasaw.voglander.manager.manager.talk;

import java.util.Collection;

/** 单工作进程的喊话租约。调用方在会话锁内判定准入、续约和失效，不维护第二份席位表。 */
public final class TalkLease {
    private static final int CAPACITY = 12;
    private static final long NEGOTIATION_MS = 8_000;
    private static final long SILENCE_MS = 3_500;
    private static final long MAX_DURATION_MS = 45_000;

    public enum Admission { AVAILABLE, FULL, BUSY }
    public enum Access { GRANTED, MISSING, EXPIRED }

    private final String device;
    private final String channel;
    private final String owner;
    private final long created;
    private long deadline;

    public TalkLease(String device, String channel, String owner, long created) {
        this.device = device;
        this.channel = channel;
        this.owner = owner;
        this.created = created;
        deadline = created + NEGOTIATION_MS;
    }

    public static Admission admit(Collection<TalkLease> active, String device, String channel) {
        if (active.size() >= CAPACITY) return Admission.FULL;
        for (TalkLease lease : active) {
            if (lease.device.equals(device) && lease.channel.equals(channel)) return Admission.BUSY;
        }
        return Admission.AVAILABLE;
    }

    public static Access access(TalkLease lease, String owner, long now) {
        if (lease == null || !lease.owner.equals(owner)) return Access.MISSING;
        return lease.expired(now) ? Access.EXPIRED : Access.GRANTED;
    }

    public void renew(long now) {
        deadline = Math.min(created + MAX_DURATION_MS, now + SILENCE_MS);
    }

    public boolean expired(long now) { return now >= deadline; }
    public String device() { return device; }
    public String channel() { return channel; }
    public String owner() { return owner; }
    public long deadline() { return deadline; }
}
