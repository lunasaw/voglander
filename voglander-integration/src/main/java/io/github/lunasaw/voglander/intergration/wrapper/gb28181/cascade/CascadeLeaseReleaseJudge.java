package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.util.Collection;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Judges whether a combined lease (media send plus pull of the local source) may be released.
 * Release needs exact terminal evidence from both sides for the same attempt and owner
 * generation. Anything else, including a single side, unknown state, still-present media,
 * a timeout or an expired lease, retains the lease. This class only judges; it deletes nothing.
 */
public final class CascadeLeaseReleaseJudge {
    public enum Side { GB_SEND, ONVIF_PULL }

    public enum State { ENDED, PRESENT, UNKNOWN }

    public enum Verdict { RELEASE, RETAIN }

    /** One side's report, produced by that side's own authenticated channel. */
    public record Evidence(UUID attemptId, UUID ownerEpoch, Side side, State state) {
    }

    /** Verdict for the lease held by the given attempt and generation. */
    public Verdict judge(UUID attemptId, UUID ownerEpoch, Collection<Evidence> reports) {
        Objects.requireNonNull(attemptId);
        Objects.requireNonNull(ownerEpoch);
        if (reports == null) {
            return Verdict.RETAIN;
        }
        Set<Side> ended = EnumSet.noneOf(Side.class);
        for (Evidence report : reports) {
            if (report == null || report.side() == null || !attemptId.equals(report.attemptId())
                || !ownerEpoch.equals(report.ownerEpoch())) {
                continue;
            }
            if (report.state() != State.ENDED) {
                return Verdict.RETAIN;
            }
            ended.add(report.side());
        }
        return ended.size() == Side.values().length ? Verdict.RELEASE : Verdict.RETAIN;
    }
}
