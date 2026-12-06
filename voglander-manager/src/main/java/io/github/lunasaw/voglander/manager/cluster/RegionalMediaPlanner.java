package io.github.lunasaw.voglander.manager.cluster;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Stateless routing policy. Route creation takes a health/capacity snapshot from the caller.
 * The elected node must be pinned by the media lease; this class never moves a live session.
 */
public final class RegionalMediaPlanner {
    public enum Health { READY, DRAINING, UNAVAILABLE, UNKNOWN }
    public enum Operation { GB_RECEIVE, ONVIF_PULL, GB_SEND }
    public enum Reason { LOCAL, POLICY_FALLBACK, NO_DEVICE_REGION, NO_ELIGIBLE_NODE }
    public enum Rejected { OUTSIDE_POLICY, NOT_READY, AT_CAPACITY, OPERATION_NOT_SUPPORTED }

    public record Request(String homeRegion, List<String> allowedFallbacks, Set<Operation> required) {
        public Request {
            allowedFallbacks = allowedFallbacks == null ? List.of() : List.copyOf(allowedFallbacks);
            required = Set.copyOf(required);
            if (required.isEmpty()) throw new IllegalArgumentException("media capabilities required");
        }
    }

    /** No URLs or credentials cross from the media-node adapter into a decision trace. */
    public record Node(String id, String region, Health health, int active, int capacity, Set<Operation> operations) {
        public Node {
            if (id == null || id.isBlank() || region == null || region.isBlank() || active < 0 || capacity <= 0) {
                throw new IllegalArgumentException("invalid node snapshot");
            }
            Objects.requireNonNull(health);
            operations = Set.copyOf(operations);
        }
    }

    public record Exclusion(String nodeId, Rejected reason) {}
    public record Decision(String nodeId, String region, Reason reason, List<Exclusion> exclusions) {}

    // For equal utilization, choose by immutable node ID so the dry-run and commit are explainable.
    private static final Comparator<Node> UTILIZATION = (a, b) -> {
        int order = Long.compare((long) a.active() * b.capacity(), (long) b.active() * a.capacity());
        return order != 0 ? order : a.id().compareTo(b.id());
    };

    public Decision decide(Request request, List<Node> snapshot) {
        if (request.homeRegion() == null || request.homeRegion().isBlank()) {
            return new Decision(null, null, Reason.NO_DEVICE_REGION, List.of());
        }
        var allowedRegions = new LinkedHashSet<String>();
        allowedRegions.add(request.homeRegion());
        allowedRegions.addAll(request.allowedFallbacks());
        var exclusions = new ArrayList<Exclusion>();
        var candidates = new ArrayList<Node>();
        for (Node node : snapshot) {
            Rejected rejected = !allowedRegions.contains(node.region()) ? Rejected.OUTSIDE_POLICY
                : node.health() != Health.READY ? Rejected.NOT_READY
                : !node.operations().containsAll(request.required()) ? Rejected.OPERATION_NOT_SUPPORTED
                : node.active() >= node.capacity() ? Rejected.AT_CAPACITY : null;
            if (rejected != null) exclusions.add(new Exclusion(node.id(), rejected));
            else candidates.add(node);
        }
        for (String region : allowedRegions) {
            Node best = candidates.stream().filter(n -> region.equals(n.region())).min(UTILIZATION).orElse(null);
            if (best != null) {
                return new Decision(best.id(), region, region.equals(request.homeRegion()) ? Reason.LOCAL : Reason.POLICY_FALLBACK,
                    List.copyOf(exclusions));
            }
        }
        return new Decision(null, null, Reason.NO_ELIGIBLE_NODE, List.copyOf(exclusions));
    }
}
