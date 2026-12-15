package io.github.lunasaw.voglander.manager.manager.talk;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TalkLeaseTest {
    @Test
    void capacityPrecedesDuplicatesAndIsSharedAcrossDevices() {
        var leases = IntStream.range(0, 12).mapToObj(i -> new TalkLease("dev", "ch" + i, "a", 0)).toList();
        assertEquals(TalkLease.Admission.FULL, TalkLease.admit(leases, "dev", "ch0"));
        assertEquals(TalkLease.Admission.FULL, TalkLease.admit(leases, "other", "ch0"));
        var partial = leases.subList(0, 11);
        assertEquals(TalkLease.Admission.BUSY, TalkLease.admit(partial, "dev", "ch0"));
        assertEquals(TalkLease.Admission.AVAILABLE, TalkLease.admit(partial, "other", "ch0"));
        assertEquals(TalkLease.Admission.AVAILABLE, TalkLease.admit(List.of(), "dev", "ch0"));
    }

    @Test
    void accessChecksOwnershipBeforeDeadlinesAndNeverExtendsPastMaximum() {
        var lease = new TalkLease("dev", "ch", "a", 10);
        assertEquals(TalkLease.Access.MISSING, TalkLease.access(null, "a", 10));
        assertEquals(TalkLease.Access.MISSING, TalkLease.access(lease, "b", 8010));
        assertEquals(TalkLease.Access.GRANTED, TalkLease.access(lease, "a", 8009));
        assertEquals(TalkLease.Access.EXPIRED, TalkLease.access(lease, "a", 8010));
        lease.renew(7000);
        assertEquals(10500, lease.deadline());
        for (long now = 10000; now <= 43000; now += 3000) lease.renew(now);
        assertEquals(45010, lease.deadline());
        assertEquals(TalkLease.Access.EXPIRED, TalkLease.access(lease, "a", 45010));
    }
}
