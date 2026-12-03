package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import java.time.Clock;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.sip.common.context.SipTransactionContext;

/** Bounded Lab-only lease proof. Only the SDK's validated initial callbacks seed it. */
@Component
@ConditionalOnProperty(name = "voglander.protocol-lab.enabled", havingValue = "true")
class LabSubscriptionDialogs {

    enum Kind { CATALOG, MOBILE_POSITION, ALARM }

    record Key(String callId, String remoteTag, String platformId) {}
    record Update(Kind kind, String platformId, int expires, Integer interval, boolean replay) {}
    private record Lease(Key key, long initialCseq, long cseq, int expires, long validUntil, Integer interval) {}
    private record Package(long cseq, String type, String id) {}
    private final Map<Key, Package> packages = new LinkedHashMap<>();
    private final Map<Kind, Lease> leases = new EnumMap<>(Kind.class);
    private final Clock clock;

    LabSubscriptionDialogs() {
        this(Clock.systemUTC());
    }

    LabSubscriptionDialogs(Clock clock) {
        this.clock = clock;
    }

    void rememberInitial(Kind kind, String platformId, Integer expires, Integer interval) {
        var context = SipTransactionContext.getCurrentTransactionInfo();
        if (context != null && "SUBSCRIBE".equals(context.getMethod())
            && context.getCSeq() != null && context.getCallId() != null && context.getFromTag() != null
            && platformId != null && expires != null && expires > 0) {
            initial(kind, new Key(context.getCallId(), context.getFromTag(), platformId),
                context.getCSeq(), expires, interval);
        }
    }

    synchronized void initial(Kind kind, Key key, long cseq, int expires, Integer interval) {
        Lease lease = leases.get(kind);
        if (expires > 0 && (lease == null || !Objects.equals(key, lease.key()))) {
            leases.put(kind, new Lease(key, cseq, cseq, expires, deadline(expires), interval));
        }
    }

    synchronized void observePackage(Key key, long cseq, String type, String id) {
        packages.putIfAbsent(key, new Package(cseq, type, id));
        if (packages.size() > 32) packages.remove(packages.keySet().iterator().next());
    }

    synchronized Update accept(Key key, long cseq, int expires, String type, String id) {
        long now = clock.millis();
        for (var entry : leases.entrySet()) {
            Lease lease = entry.getValue();
            if (!Objects.equals(lease.key(), key) || now >= lease.validUntil() || cseq < lease.cseq()) continue;
            Package packet = packages.get(key);
            if (packet == null || packet.cseq() != lease.initialCseq() || !Objects.equals(type, packet.type())
                || !Objects.equals(id, packet.id()) || cseq <= lease.initialCseq()) return null;
            if (cseq == lease.cseq()) {
                return lease.expires() == expires ? new Update(entry.getKey(), key.platformId(),
                    expires, lease.interval(), true) : null;
            }
            if (lease.expires() == 0 || expires < 0) return null;
            // A short tombstone allows the transaction to replay unsubscribe without reviving a lease.
            entry.setValue(new Lease(key, lease.initialCseq(), cseq, expires, deadline(expires == 0 ? 32 : expires), lease.interval()));
            return new Update(entry.getKey(), key.platformId(), expires, lease.interval(), false);
        }
        return null;
    }

    private long deadline(int seconds) {
        return clock.millis() + seconds * 1000L;
    }
}
