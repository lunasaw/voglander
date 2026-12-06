package io.github.lunasaw.voglander.manager.cluster;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.*;

class RegionalMediaPlannerTest {
    private final RegionalMediaPlanner planner = new RegionalMediaPlanner();
    private static final Set<Operation> GB_CASCADE = Set.of(Operation.GB_RECEIVE, Operation.GB_SEND);

    private static Node n(String id, String region, Health health, int sessions, int capacity, Set<Operation> operations) {
        return new Node(id, region, health, sessions, capacity, operations);
    }

    @Test
    void choosesSameRegionAndThenLowestUseNotLowestAbsoluteSessionCount() {
        var request = new Request("east", List.of("south"), GB_CASCADE);
        var result = planner.decide(request, List.of(n("a","east",Health.READY,10,20,GB_CASCADE),
            n("b","east",Health.READY,51,200,GB_CASCADE),n("c","south",Health.READY,0,100,GB_CASCADE)));
        assertEquals("b", result.nodeId());
        assertEquals(Reason.LOCAL, result.reason());
    }

    @Test
    void neverRoutesOutsideExplicitFallbacksAndRequiresIngressAndEgressOnSameNode() {
        var east = n("east01","east",Health.READY,0,100,Set.of(Operation.GB_RECEIVE));
        var south = n("south01","south",Health.READY,0,100,GB_CASCADE);
        var denied = planner.decide(new Request("east", List.of(), GB_CASCADE), List.of(east,south));
        assertNull(denied.nodeId());
        assertEquals(Reason.NO_ELIGIBLE_NODE, denied.reason());
        assertEquals(List.of(new Exclusion(east.id(), Rejected.OPERATION_NOT_SUPPORTED),
            new Exclusion(south.id(), Rejected.OUTSIDE_POLICY)), denied.exclusions());
        var allowed = planner.decide(new Request("east", List.of("south"), GB_CASCADE), List.of(east,south));
        assertEquals(south.id(), allowed.nodeId());
        assertEquals(Reason.POLICY_FALLBACK, allowed.reason());
    }

    @Test
    void excludesUnavailableDrainingUnknownAndSaturatedNodes() {
        var result=planner.decide(new Request("east", List.of("south","west"), GB_CASCADE), List.of(
            n("a","east",Health.DRAINING,0,2,GB_CASCADE),n("b","east",Health.UNAVAILABLE,1,2,GB_CASCADE),
            n("c","east",Health.UNKNOWN,0,2,GB_CASCADE),n("d","east",Health.READY,2,2,GB_CASCADE),
            n("w","west",Health.READY,0,20,GB_CASCADE),n("s","south",Health.READY,4,20,GB_CASCADE)));
        assertEquals("s", result.nodeId());
        assertEquals(4,result.exclusions().size());
        assertEquals(Rejected.AT_CAPACITY,result.exclusions().get(3).reason());
    }

    @Test
    void unassignedDeviceDoesNotInheritArbitraryRegionAndTiesAreStable() {
        var a=n("a","east",Health.READY,0,10,GB_CASCADE);
        var b=n("b","east",Health.READY,0,10,GB_CASCADE);
        assertEquals(Reason.NO_DEVICE_REGION, planner.decide(new Request(null,List.of("east"),GB_CASCADE),List.of(a)).reason());
        assertEquals("a",planner.decide(new Request("east",List.of(),GB_CASCADE),List.of(b,a)).nodeId());
    }
}
