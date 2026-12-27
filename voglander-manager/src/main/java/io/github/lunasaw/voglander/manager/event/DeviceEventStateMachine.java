package io.github.lunasaw.voglander.manager.event;

import java.util.List;
import java.util.Objects;

import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventModeEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventSignalOutcomeEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventStatusEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.DeletionBounds;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSignalRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSourceStateRow;

/**
 * Pure deterministic state machine for Device Perception Events V1.0 (§04, §05, §10–§15, E01–E26).
 * <p>
 * Evaluates source state, target event selection (correlation-first including E26 A/B coexistence),
 * monotonic {@code last_observed_at} guard, wholesale order watermark replacement, and gap control
 * without performing any direct I/O.
 */
@Component
public class DeviceEventStateMachine {

    public static final String CONTINUITY_PULSE = "PULSE";
    public static final String CONTINUITY_LIVE = "LIVE";
    public static final String CONTINUITY_GAP = "GAP";

    private final DeviceEventCanonicalCodec codec;

    public DeviceEventStateMachine(DeviceEventCanonicalCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec must not be null");
    }

    /** Evidence of a discarded recovery. Contains no replayable payload and is scoped to the next synchronization. */
    public record MissedRecovery(String fingerprint, String dedupKey, String correlationKey,
                                 String sequence, String sequenceScope, String occurredAt,
                                 long stateVersion, long captureEpoch, String holder, long nextGeneration) {
        /** A property fence on the same live session does not erase evidence for unrelated properties. */
        public MissedRecovery afterPropertyFence(SubscriptionPermit previous, SubscriptionPermit next) {
            if (previous.generation() != nextGeneration || !previous.holderNodeId().equals(holder)
                    || !previous.afterDeletion().equals(next)) {
                throw new IllegalStateException("Mismatched property fence");
            }
            return new MissedRecovery(fingerprint, dedupKey, correlationKey, sequence, sequenceScope, occurredAt,
                stateVersion, captureEpoch, holder, next.generation());
        }

        boolean currentFor(SubscriptionPermit permit, EventSourceStateRow source) {
            return permit != null && source != null && nextGeneration == permit.generation()
                && holder.equals(permit.holderNodeId()) && fingerprint.equals(source.sourceFingerprint())
                && stateVersion == source.stateVersion() && captureEpoch == source.captureEpoch();
        }

        boolean conflictsWith(ValidatedSignal incoming) {
            return dedupKey.equals(incoming.dedupKey())
                && (incoming.signalType() != DeviceSignalTypeEnum.INACTIVE
                    || !Objects.equals(correlationKey, incoming.correlationKey())
                    || !Objects.equals(sequence, incoming.sourceSequence())
                    || !Objects.equals(sequenceScope, incoming.sequenceScope())
                    || !Objects.equals(occurredAt, incoming.occurredAt()));
        }

        MissedRecovery afterObservation() {
            return new MissedRecovery(fingerprint, dedupKey, correlationKey, sequence, sequenceScope, occurredAt,
                Math.incrementExact(stateVersion), captureEpoch, holder, nextGeneration);
        }

        @Override
        public String toString() {
            return "MissedRecovery[redacted]";
        }
    }

    record ValidatedSignal(
        String signalId,
        DeviceEventProtocolEnum protocol,
        String siteId,
        String deviceId,
        String channelId,
        String registrationId,
        String channelRegistrationId,
        String deviceName,
        String channelName,
        String eventType,
        String sourceFingerprint,
        String sourceIdentity,
        String sourceKey,
        String originalType,
        DeviceSignalTypeEnum signalType,
        Boolean active,
        DeviceEventDedupStrategyEnum dedupStrategy,
        String dedupKey,
        long captureEpoch,
        String subscriptionEpoch,
        String receivedAt,
        String occurredAt,
        String sourceNotificationId,
        String sourceEventId,
        String correlationKey,
        String sourceSequence,
        String sequenceScope,
        String retainedSequence,
        boolean crossGapResetSafeSequence,
        String description,
        String sourceLevel,
        String attributesText,
        DeviceEventDiagnosticCode warningCode,
        String warningReason
    ) {
        Integer activeAsBit() {
            if (active == null) {
                return null;
            }
            return active ? 1 : 0;
        }
    }

    enum SourceAction {
        INSERT,
        UPDATE,
        NONE
    }

    enum EventAction {
        INSERT,
        UPDATE,
        NONE
    }

    record TransitionPlan(
        boolean accepted,
        boolean duplicate,
        DeviceEventDiagnosticCode diagnosticCode,
        String reason,
        SourceAction sourceAction,
        EventSourceStateRow nextSource,
        EventAction eventAction,
        String expectedEventStatus,
        Long expectedEventRevision,
        EventRow nextEvent,
        EventSignalRow signalToInsert,
        DeviceEventSignalOutcomeEnum outcome,
        DeviceEventCommittedAppEvent.ChangeType publicChangeType,
        DeviceEventDiagnosticCode postCommitWarningCode,
        String postCommitWarningReason
    ) {
        static TransitionPlan rejected(DeviceEventDiagnosticCode code, String reason) {
            return new TransitionPlan(false, false, code, reason,
                SourceAction.NONE, null, EventAction.NONE, null, null, null, null, null, null, null, null);
        }

        static TransitionPlan duplicateGap(long captureEpoch) {
            return new TransitionPlan(false, true, null, null,
                SourceAction.NONE, null, EventAction.NONE, null, null, null, null, null, null, null, null);
        }
    }

    private enum OrderComparison {
        NEWER,
        EQUAL_TIME_NO_SEQ,
        STALE,
        UNORDERABLE
    }

    /**
     * Evaluates the state transition for a validated, non-duplicate signal.
     */
    TransitionPlan evaluateSignal(ValidatedSignal sig,
                                  EventSourceStateRow existingSource,
                                  EventRow activeEvent,
                                  List<EventRow> correlatedEvents) {
        if (sig.protocol() == DeviceEventProtocolEnum.GB28181) {
            return evaluateGb28181(sig, existingSource);
        }
        return evaluateOnvif(sig, existingSource, activeEvent, correlatedEvents == null ? List.of() : correlatedEvents);
    }

    /** A single validated watermark. Never combine the sequence of one input with another input's time. */
    public record ObservationOrder(String sequence, String sequenceScope, String occurredAt) {}

    /**
     * Evaluates an independent gap control transition ({@code OFFLINE}, {@code DELETED},
     * {@code SUBSCRIPTION_LOST}, {@code OBSERVATION_GAP}). Never produces a {@code tb_event_signal} row.
     */
    TransitionPlan evaluateGap(EventSourceStateRow existingSource,
                               EventRow activeEvent,
                               long expectedCaptureEpoch,
                               DeviceEventGapReasonEnum gapReason,
                               String gapAt) {
        return evaluateGap(existingSource, activeEvent, expectedCaptureEpoch, gapReason, gapAt, null);
    }

    TransitionPlan evaluateGap(EventSourceStateRow existingSource, EventRow activeEvent, long expectedCaptureEpoch,
                               DeviceEventGapReasonEnum gapReason, String gapAt, ObservationOrder order) {
        if (existingSource == null) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, "event source does not exist");
        }
        if (!DeviceEventProtocolEnum.ONVIF.name().equals(existingSource.protocol())) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, "gap control applies only to ONVIF sources");
        }
        if (gapReason == null || gapAt == null) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, "gapReason and gapAt are required");
        }
        boolean interrupted = CONTINUITY_GAP.equals(existingSource.continuity());
        if (interrupted) {
            if (existingSource.captureEpoch() != expectedCaptureEpoch + 1 || activeEvent != null) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION,
                    "gap control is outside the interrupted generation");
            }
            if (gapReason != DeviceEventGapReasonEnum.DELETED || order == null) {
                return gapReason.name().equals(existingSource.gapReason())
                    ? TransitionPlan.duplicateGap(existingSource.captureEpoch())
                    : TransitionPlan.rejected(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION,
                        "another control already interrupted this generation");
            }
            // A later property deletion is ordering evidence within the same interruption. A second
            // notification can have been decoded against the pre-transaction version of this source.
            var previous = new ObservationOrder(existingSource.lastSequence(), existingSource.sequenceScope(),
                existingSource.lastOrderAt());
            boolean sameSequence = previous.sequence() != null && order.sequence() != null
                && Objects.equals(previous.sequenceScope(), order.sequenceScope());
            if (sameSequence ? previous.sequence().equals(order.sequence())
                    : previous.occurredAt() != null && previous.occurredAt().equals(order.occurredAt())) {
                return TransitionPlan.duplicateGap(existingSource.captureEpoch());
            }
            if (compareAgainstWatermark(previous.sequence(), previous.sequenceScope(), previous.occurredAt(),
                    order.sequence(), order.sequenceScope(), order.occurredAt()) != OrderComparison.NEWER) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "deletion does not advance the interrupted source");
            }
        } else if (existingSource.captureEpoch() != expectedCaptureEpoch) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION,
                "stale capture_epoch on gap control");
        } else if (order != null && !advancesLiveOrder(existingSource, activeEvent, order)) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "ordered interruption does not advance source and active event");
        }

        EventSourceStateRow nextSource = new EventSourceStateRow(
            existingSource.sourceId(),
            existingSource.siteId(),
            existingSource.protocol(),
            existingSource.eventType(),
            existingSource.deviceId(),
            existingSource.channelId(),
            existingSource.channelRef(),
            existingSource.registrationId(),
            existingSource.channelRegistrationId(),
            existingSource.sourceFingerprint(),
            existingSource.sourceIdentity(),
            existingSource.dedupStrategy(),
            CONTINUITY_GAP,
            null,
            interrupted ? existingSource.captureEpoch() : existingSource.captureEpoch() + 1,
            order == null ? existingSource.lastSequence() : order.sequence(),
            order == null ? existingSource.sequenceScope() : order.sequenceScope(),
            order == null ? existingSource.lastOrderAt() : order.occurredAt(),
            interrupted ? existingSource.gapReason() : gapReason.name(),
            interrupted ? existingSource.gapAt() : gapAt,
            existingSource.stateVersion() + 1,
            gapAt
        );

        EventAction eventAction = EventAction.NONE;
        String expectedStatus = null;
        Long expectedRevision = null;
        EventRow nextEvent = null;
        DeviceEventCommittedAppEvent.ChangeType publicChange = null;

        if (activeEvent != null) {
            eventAction = EventAction.UPDATE;
            expectedStatus = activeEvent.status();
            expectedRevision = activeEvent.revision();
            nextEvent = new EventRow(
                activeEvent.eventId(),
                activeEvent.sourceId(),
                activeEvent.siteId(),
                activeEvent.protocol(),
                activeEvent.eventType(),
                activeEvent.deviceId(),
                activeEvent.channelId(),
                activeEvent.channelRef(),
                activeEvent.deviceName(),
                activeEvent.channelName(),
                activeEvent.sourceKey(),
                activeEvent.originalType(),
                activeEvent.eventMode(),
                DeviceEventStatusEnum.UNKNOWN.name(),
                activeEvent.revision() + 1,
                null,
                activeEvent.occurredAt(),
                activeEvent.receivedAt(),
                gapAt,
                activeEvent.lastObservedAt(),
                null,
                activeEvent.searchAt(),
                activeEvent.description(),
                activeEvent.sourceLevel(),
                activeEvent.correlationKey(),
                activeEvent.lastSequence(),
                activeEvent.sequenceScope(),
                activeEvent.lastOrderAt()
            );
            publicChange = DeviceEventCommittedAppEvent.ChangeType.UPDATED;
        }

        return new TransitionPlan(
            true, false, null, null,
            SourceAction.UPDATE, nextSource,
            eventAction, expectedStatus, expectedRevision, nextEvent,
            null, null, publicChange, null, null
        );
    }

    // -------------------------------------------------------------------------
    // GB28181 (INSTANT / OCCURRED, rev=1)
    // -------------------------------------------------------------------------

    private TransitionPlan evaluateGb28181(ValidatedSignal sig, EventSourceStateRow existingSource) {
        if (sig.signalType() != DeviceSignalTypeEnum.TRIGGER || sig.active() != null) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                "GB28181 accepts TRIGGER without boolean active flag");
        }

        String sourceId = existingSource != null ? existingSource.sourceId() : EventUtcTimestamps.newId32();
        SourceAction sourceAction = existingSource == null ? SourceAction.INSERT : SourceAction.UPDATE;
        EventSourceStateRow nextSource = existingSource == null
            ? new EventSourceStateRow(
                sourceId, sig.siteId(), sig.protocol().name(), sig.eventType(),
                sig.deviceId(), sig.channelId(), sig.channelId() == null ? "" : sig.channelId(),
                sig.registrationId(), sig.channelRegistrationId(),
                sig.sourceFingerprint(), sig.sourceIdentity(),
                sig.dedupStrategy().wireValue(), CONTINUITY_PULSE, null,
                sig.captureEpoch(), null, null, null, null, null,
                1L, sig.receivedAt())
            : new EventSourceStateRow(
                existingSource.sourceId(), existingSource.siteId(), existingSource.protocol(), existingSource.eventType(),
                existingSource.deviceId(), existingSource.channelId(), existingSource.channelRef(),
                existingSource.registrationId(), existingSource.channelRegistrationId(),
                existingSource.sourceFingerprint(), existingSource.sourceIdentity(),
                existingSource.dedupStrategy(), CONTINUITY_PULSE, null,
                existingSource.captureEpoch(), null, null, null, null, null,
                existingSource.stateVersion() + 1, sig.receivedAt());

        String eventId = EventUtcTimestamps.newId32();
        EventRow nextEvent = new EventRow(
            eventId, sourceId, sig.siteId(), sig.protocol().name(), sig.eventType(),
            sig.deviceId(), sig.channelId(), sig.channelId() == null ? "" : sig.channelId(),
            sig.deviceName(), sig.channelId() == null ? null : sig.channelName(),
            null, sig.originalType(),
            DeviceEventModeEnum.INSTANT.name(), DeviceEventStatusEnum.OCCURRED.name(), 1L, null,
            sig.occurredAt(), sig.receivedAt(), sig.receivedAt(),
            null, null, sig.occurredAt() != null ? sig.occurredAt() : sig.receivedAt(),
            sig.description(), sig.sourceLevel(),
            null, null, null, null
        );

        EventSignalRow signalRow = buildSignalRow(sig, sourceId, DeviceEventSignalOutcomeEnum.CREATED, eventId, 1L, sig.occurredAt());

        return new TransitionPlan(
            true, false, null, null,
            sourceAction, nextSource,
            EventAction.INSERT, null, null, nextEvent,
            signalRow, DeviceEventSignalOutcomeEnum.CREATED,
            DeviceEventCommittedAppEvent.ChangeType.CREATED,
            sig.warningCode(), sig.warningReason()
        );
    }

    // -------------------------------------------------------------------------
    // ONVIF (DURATION / SNAPSHOT / ACTIVE / INACTIVE / E26)
    // -------------------------------------------------------------------------

    private TransitionPlan evaluateOnvif(ValidatedSignal sig,
                                         EventSourceStateRow existingSource,
                                         EventRow activeEvent,
                                         List<EventRow> correlatedEvents) {
        if (existingSource != null && sig.captureEpoch() != existingSource.captureEpoch()) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION,
                "signal capture_epoch does not match current source capture_epoch");
        }

        if (sig.sourceSequence() == null && sig.occurredAt() == null) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "ONVIF state requires a reliable sequence or trusted source timestamp");
        }
        List<EventRow> correlatedUnknowns = correlatedEvents.stream()
            .filter(e -> DeviceEventStatusEnum.UNKNOWN.name().equals(e.status()))
            .toList();
        if (correlatedUnknowns.size() > 1) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "ambiguous multiple UNKNOWN events for correlation_key");
        }
        EventRow correlatedUnknown = correlatedUnknowns.isEmpty() ? null : correlatedUnknowns.get(0);
        boolean hasCorrelatedActive = correlatedEvents.stream()
            .anyMatch(e -> DeviceEventStatusEnum.ACTIVE.name().equals(e.status()));
        boolean hasCorrelatedEnded = correlatedEvents.stream()
            .anyMatch(e -> DeviceEventStatusEnum.ENDED.name().equals(e.status()));

        TransitionPlan plan = switch (sig.signalType()) {
            case SNAPSHOT -> evaluateOnvifSnapshot(sig, existingSource, activeEvent);
            case ACTIVE -> evaluateOnvifActive(sig, existingSource, activeEvent, correlatedUnknown,
                hasCorrelatedActive, hasCorrelatedEnded);
            case INACTIVE -> evaluateOnvifInactive(sig, existingSource, activeEvent, correlatedUnknown,
                hasCorrelatedActive, hasCorrelatedEnded);
            case TRIGGER -> TransitionPlan.rejected(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                "ONVIF does not accept TRIGGER signalType");
        };
        // The scoped bound can veto a transition, but must not replace a more precise
        // correlation or slot-conflict rejection from the state machine.
        // E20/E26: a specific historical movement uses its own sequence for recovery.
        // A snapshot is never proof of identity, even if it carries the same correlation key.
        if (plan.accepted() && (correlatedUnknown == null || sig.signalType() == DeviceSignalTypeEnum.SNAPSHOT)
                && staleSequence(sig.retainedSequence(), sig.sourceSequence())) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "input does not advance its retained sequence scope");
        }
        return plan;
    }

    boolean staleSequence(String retained, String incoming) {
        return retained != null && incoming != null && codec.compareCanonicalSequences(incoming, retained) <= 0;
    }

    // An Initialized observation may move the source to a different sequence scope without
    // changing the active event. A fresh time in that scope cannot override its reliable counter.
    private boolean advancesLiveOrder(EventSourceStateRow source, EventRow active, ObservationOrder next) {
        return compareAgainstWatermark(source.lastSequence(), source.sequenceScope(), source.lastOrderAt(),
                   next.sequence(), next.sequenceScope(), next.occurredAt()) == OrderComparison.NEWER
            && (active == null || compareAgainstWatermark(active.lastSequence(), active.sequenceScope(), active.lastOrderAt(),
                   next.sequence(), next.sequenceScope(), next.occurredAt()) == OrderComparison.NEWER);
    }

    // A reliable counter can order an observation, but cannot supply an on1-time notification key.
    // In particular the event being closed may be a historical A, not the currently active B.
    boolean invalidTimeKey(ValidatedSignal sig, EventRow active, List<EventRow> correlated) {
        if (sig.dedupStrategy() != DeviceEventDedupStrategyEnum.ON1_TIME) {
            return false;
        }
        EventRow target = sig.signalType() == DeviceSignalTypeEnum.SNAPSHOT ? active
            : correlated.stream().filter(e -> DeviceEventStatusEnum.UNKNOWN.name().equals(e.status()))
                .findFirst().orElse(active);
        return sig.occurredAt() == null || target != null && rolledBack(target, sig.occurredAt());
    }

    private boolean couldRecover(EventSourceStateRow source, EventRow active, MissedRecovery lost) {
        return active != null && DeviceEventStatusEnum.ACTIVE.name().equals(active.status())
            && CONTINUITY_LIVE.equals(source.continuity()) && lost.captureEpoch() == source.captureEpoch()
            && Objects.equals(active.correlationKey(), lost.correlationKey())
            && (!DeviceEventDedupStrategyEnum.ON1_TIME.wireValue().equals(source.dedupStrategy())
                || lost.occurredAt() != null && !rolledBack(active, lost.occurredAt()))
            && advancesLiveOrder(source, active, new ObservationOrder(lost.sequence(), lost.sequenceScope(), lost.occurredAt()));
    }

    /** Transfer evidence only over one known transition, never across an unseen write or another movement. */
    boolean remainsUnresolved(EventSourceStateRow source, EventRow active, TransitionPlan plan, MissedRecovery lost) {
        if (!couldRecover(source, active, lost) || plan.nextSource().stateVersion() != lost.stateVersion() + 1) {
            return false;
        }
        EventRow changed = plan.nextEvent();
        EventRow nextActive = changed != null && changed.eventId().equals(active.eventId()) ? changed : active;
        return couldRecover(plan.nextSource(), nextActive, lost);
    }

    /** A newer synchronization can establish a loss, but can never stand in for the missing end. */
    boolean confirmsLoss(ValidatedSignal snapshot, EventSourceStateRow source, EventRow active, MissedRecovery lost) {
        if (snapshot.protocol() != DeviceEventProtocolEnum.ONVIF || snapshot.signalType() != DeviceSignalTypeEnum.SNAPSHOT
                || !Boolean.FALSE.equals(snapshot.active()) || active == null || source == null
                || staleSequence(snapshot.retainedSequence(), snapshot.sourceSequence())
                || source.stateVersion() != lost.stateVersion() || source.captureEpoch() != snapshot.captureEpoch()
                || !snapshot.sourceFingerprint().equals(lost.fingerprint()) || lost.dedupKey().equals(snapshot.dedupKey())
                || snapshot.correlationKey() != null && !snapshot.correlationKey().equals(active.correlationKey())) {
            return false;
        }
        // These comparisons are not transitive across counter scopes. Check both inputs
        // independently, then prove that the snapshot follows the discarded recovery.
        return couldRecover(source, active, lost)
            && advancesLiveOrder(source, active,
                new ObservationOrder(snapshot.sourceSequence(), snapshot.sequenceScope(), snapshot.occurredAt()))
            && compareAgainstWatermark(lost.sequence(), lost.sequenceScope(), lost.occurredAt(),
                snapshot.sourceSequence(), snapshot.sequenceScope(), snapshot.occurredAt()) == OrderComparison.NEWER;
    }

    private TransitionPlan evaluateOnvifSnapshot(ValidatedSignal sig,
                                                 EventSourceStateRow existingSource,
                                                 EventRow activeEvent) {
        if (sig.active() == null) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.INVALID_BOOLEAN,
                "ONVIF SNAPSHOT requires boolean active state");
        }
        if (isStaleAfterGap(existingSource, sig)) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "SNAPSHOT does not advance the comparable pre-gap watermark");
        }
        if (existingSource != null && CONTINUITY_LIVE.equals(existingSource.continuity())) {
            var order = new ObservationOrder(sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
            if (!advancesLiveOrder(existingSource, activeEvent, order)) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "SNAPSHOT does not advance source and active event");
            }
            if (activeEvent != null && !sig.active()) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "SNAPSHOT(false) conflicts with ACTIVE event without confirmed gap");
            }
        }

        String sourceId = existingSource != null ? existingSource.sourceId() : EventUtcTimestamps.newId32();
        SourceAction sourceAction = existingSource == null ? SourceAction.INSERT : SourceAction.UPDATE;
        EventSourceStateRow nextSource = buildLiveSource(
            sig, existingSource, sourceId, sig.activeAsBit(),
            sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());

        EventSignalRow signalRow = buildSignalRow(sig, sourceId, DeviceEventSignalOutcomeEnum.BASELINE, null, null, sig.occurredAt());

        return new TransitionPlan(
            true, false, null, null,
            sourceAction, nextSource,
            EventAction.NONE, null, null, null,
            signalRow, DeviceEventSignalOutcomeEnum.BASELINE, null,
            sig.warningCode(), sig.warningReason()
        );
    }

    private TransitionPlan evaluateOnvifActive(ValidatedSignal sig,
                                               EventSourceStateRow existingSource,
                                               EventRow activeEvent,
                                               EventRow correlatedUnknown,
                                               boolean hasCorrelatedActive,
                                               boolean hasCorrelatedEnded) {
        if (!Boolean.TRUE.equals(sig.active())) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.INVALID_BOOLEAN,
                "ACTIVE signal requires active=true");
        }

        // E26: Correlated UNKNOWN event A + existing ACTIVE event B -> reject MULTIPLE_ACTIVE with zero mutations.
        if (correlatedUnknown != null && activeEvent != null) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.MULTIPLE_ACTIVE,
                "cannot resume UNKNOWN event A while another event B is ACTIVE on the same source");
        }

        // P1-3: Late ACTIVE referencing an already-ENDED correlation_key must be rejected with zero DB mutations.
        if (correlatedUnknown == null && !hasCorrelatedActive && hasCorrelatedEnded) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "late ACTIVE references an already-ENDED correlation_key");
        }

        // Case 2b: Resume UNKNOWN event A (no active event B).
        if (correlatedUnknown != null) {
            if (!canResumeUnknownByCrossGapSequence(correlatedUnknown, sig)) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "resuming UNKNOWN event requires correlation_key and cross-gap reset-safe sequence");
            }
            // A matching movement can establish identity, but cannot make an activation
            // older than the latest confirmed removal of this property current again.
            if (DeviceEventGapReasonEnum.DELETED.name().equals(existingSource.gapReason())
                    && isStaleAfterGap(existingSource, sig)) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "activation predates the property deletion");
            }
            String sourceId = existingSource.sourceId();
            TimeAdvance observed = computeActiveTimeAdvance(correlatedUnknown, sig.occurredAt());
            EventRow resumed = new EventRow(
                correlatedUnknown.eventId(),
                correlatedUnknown.sourceId(),
                correlatedUnknown.siteId(),
                correlatedUnknown.protocol(),
                correlatedUnknown.eventType(),
                correlatedUnknown.deviceId(),
                correlatedUnknown.channelId(),
                correlatedUnknown.channelRef(),
                correlatedUnknown.deviceName(),
                correlatedUnknown.channelName(),
                correlatedUnknown.sourceKey(),
                correlatedUnknown.originalType(),
                correlatedUnknown.eventMode(),
                DeviceEventStatusEnum.ACTIVE.name(),
                correlatedUnknown.revision() + 1,
                1,
                correlatedUnknown.occurredAt(),
                correlatedUnknown.receivedAt(),
                sig.receivedAt(),
                observed.newLastObservedAt(),
                null,
                correlatedUnknown.searchAt(),
                correlatedUnknown.description(),
                correlatedUnknown.sourceLevel(),
                correlatedUnknown.correlationKey(),
                sig.sourceSequence(),
                sig.sequenceScope(),
                observed.effectiveOrderAt()
            );

            // P2-4: Guard source watermark so resuming A never regresses a newer post-gap SNAPSHOT watermark.
            boolean shouldAdvanceWatermark = advancesSource(existingSource, sig, observed.effectiveOrderAt());
            EventSourceStateRow nextSource = buildLiveSource(
                sig, existingSource, sourceId, 1,
                shouldAdvanceWatermark ? sig.sourceSequence() : existingSource.lastSequence(),
                shouldAdvanceWatermark ? sig.sequenceScope() : existingSource.sequenceScope(),
                shouldAdvanceWatermark ? observed.effectiveOrderAt() : existingSource.lastOrderAt());
            // P1-1: Preserve signal's own clock-validated sig.occurredAt() in tb_event_signal.occurred_at.
            EventSignalRow signalRow = buildSignalRow(
                sig, sourceId, DeviceEventSignalOutcomeEnum.UPDATED, resumed.eventId(), resumed.revision(),
                sig.occurredAt());

            return new TransitionPlan(
                true, false, null, null,
                SourceAction.UPDATE, nextSource,
                EventAction.UPDATE, correlatedUnknown.status(), correlatedUnknown.revision(), resumed,
                signalRow, DeviceEventSignalOutcomeEnum.UPDATED,
                DeviceEventCommittedAppEvent.ChangeType.UPDATED,
                firstWarningCode(sig.warningCode(), observed.warningCode()),
                firstWarningReason(sig.warningReason(), observed.warningReason())
            );
        }

        // Case 2c: Update existing ACTIVE event.
        if (activeEvent != null) {
            if (sig.correlationKey() != null
                    && activeEvent.correlationKey() != null
                    && !sig.correlationKey().equals(activeEvent.correlationKey())) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.MULTIPLE_ACTIVE,
                    "ACTIVE signal correlation_key conflicts with currently ACTIVE event");
            }
            OrderComparison sourceCmp = compareAgainstWatermark(
                existingSource.lastSequence(), existingSource.sequenceScope(), existingSource.lastOrderAt(),
                sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
            if (sourceCmp != OrderComparison.NEWER) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "ACTIVE signal does not advance source order watermark");
            }
            OrderComparison eventCmp = compareAgainstWatermark(
                activeEvent.lastSequence(), activeEvent.sequenceScope(), activeEvent.lastOrderAt(),
                sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
            if (eventCmp != OrderComparison.NEWER) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "ACTIVE signal does not advance active event order watermark");
            }

            TimeAdvance observed = computeActiveTimeAdvance(activeEvent, sig.occurredAt());
            boolean publicTimeAdvanced = observed.advanced();
            long nextRevision = publicTimeAdvanced ? activeEvent.revision() + 1 : activeEvent.revision();
            String nextUpdatedAt = publicTimeAdvanced ? sig.receivedAt() : activeEvent.updatedAt();
            DeviceEventSignalOutcomeEnum outcome = publicTimeAdvanced
                ? DeviceEventSignalOutcomeEnum.UPDATED : DeviceEventSignalOutcomeEnum.OBSERVED;
            DeviceEventCommittedAppEvent.ChangeType changeType = publicTimeAdvanced
                ? DeviceEventCommittedAppEvent.ChangeType.UPDATED : null;

            String nextCorrelationKey = activeEvent.correlationKey() != null
                ? activeEvent.correlationKey() : sig.correlationKey();
            EventRow updatedEvent = new EventRow(
                activeEvent.eventId(),
                activeEvent.sourceId(),
                activeEvent.siteId(),
                activeEvent.protocol(),
                activeEvent.eventType(),
                activeEvent.deviceId(),
                activeEvent.channelId(),
                activeEvent.channelRef(),
                activeEvent.deviceName(),
                activeEvent.channelName(),
                activeEvent.sourceKey(),
                activeEvent.originalType(),
                activeEvent.eventMode(),
                DeviceEventStatusEnum.ACTIVE.name(),
                nextRevision,
                1,
                activeEvent.occurredAt(),
                activeEvent.receivedAt(),
                nextUpdatedAt,
                observed.newLastObservedAt(),
                null,
                activeEvent.searchAt(),
                activeEvent.description(),
                activeEvent.sourceLevel(),
                nextCorrelationKey,
                sig.sourceSequence(),
                sig.sequenceScope(),
                observed.effectiveOrderAt()
            );

            EventSourceStateRow nextSource = buildLiveSource(
                sig, existingSource, existingSource.sourceId(), 1,
                sig.sourceSequence(), sig.sequenceScope(), observed.effectiveOrderAt());
            // P1-1: Preserve signal's own clock-validated sig.occurredAt() in tb_event_signal.occurred_at.
            EventSignalRow signalRow = buildSignalRow(
                sig, existingSource.sourceId(), outcome, updatedEvent.eventId(), nextRevision,
                sig.occurredAt());

            return new TransitionPlan(
                true, false, null, null,
                SourceAction.UPDATE, nextSource,
                EventAction.UPDATE, activeEvent.status(), activeEvent.revision(), updatedEvent,
                signalRow, outcome, changeType,
                firstWarningCode(sig.warningCode(), observed.warningCode()),
                firstWarningReason(sig.warningReason(), observed.warningReason())
            );
        }

        // Case 2d: No active event and no correlated UNKNOWN event.
        if (isStaleAfterGap(existingSource, sig)) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "ACTIVE does not advance the comparable pre-gap watermark");
        }
        if (existingSource != null && CONTINUITY_LIVE.equals(existingSource.continuity())) {
            OrderComparison cmp = compareAgainstWatermark(
                existingSource.lastSequence(), existingSource.sequenceScope(), existingSource.lastOrderAt(),
                sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
            if (cmp != OrderComparison.NEWER) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "ACTIVE signal does not advance LIVE source watermark");
            }
            // Known baseline is already true (e.g., after SNAPSHOT(true)): repeated true is BASELINE, not a new event.
            if (Integer.valueOf(1).equals(existingSource.baselineActive())) {
                EventSourceStateRow nextSource = buildLiveSource(
                    sig, existingSource, existingSource.sourceId(), 1,
                    sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
                EventSignalRow signalRow = buildSignalRow(
                    sig, existingSource.sourceId(), DeviceEventSignalOutcomeEnum.BASELINE, null, null, sig.occurredAt());
                return new TransitionPlan(
                    true, false, null, null,
                    SourceAction.UPDATE, nextSource,
                    EventAction.NONE, null, null, null,
                    signalRow, DeviceEventSignalOutcomeEnum.BASELINE, null,
                    sig.warningCode(), sig.warningReason()
                );
            }
        }

        String sourceId = existingSource != null ? existingSource.sourceId() : EventUtcTimestamps.newId32();
        SourceAction sourceAction = existingSource == null ? SourceAction.INSERT : SourceAction.UPDATE;
        EventSourceStateRow nextSource = buildLiveSource(
            sig, existingSource, sourceId, 1,
            sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());

        String eventId = EventUtcTimestamps.newId32();
        EventRow newEvent = new EventRow(
            eventId, sourceId, sig.siteId(), sig.protocol().name(), sig.eventType(),
            sig.deviceId(), sig.channelId(), sig.channelId() == null ? "" : sig.channelId(),
            sig.deviceName(), sig.channelId() == null ? null : sig.channelName(),
            sig.sourceKey(), sig.originalType(),
            DeviceEventModeEnum.DURATION.name(), DeviceEventStatusEnum.ACTIVE.name(), 1L, 1,
            sig.occurredAt(), sig.receivedAt(), sig.receivedAt(),
            sig.occurredAt(), null,
            sig.occurredAt() != null ? sig.occurredAt() : sig.receivedAt(),
            sig.description(), sig.sourceLevel(),
            sig.correlationKey(), sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt()
        );
        EventSignalRow signalRow = buildSignalRow(
            sig, sourceId, DeviceEventSignalOutcomeEnum.CREATED, eventId, 1L, sig.occurredAt());

        return new TransitionPlan(
            true, false, null, null,
            sourceAction, nextSource,
            EventAction.INSERT, null, null, newEvent,
            signalRow, DeviceEventSignalOutcomeEnum.CREATED,
            DeviceEventCommittedAppEvent.ChangeType.CREATED,
            sig.warningCode(), sig.warningReason()
        );
    }

    private TransitionPlan evaluateOnvifInactive(ValidatedSignal sig,
                                                 EventSourceStateRow existingSource,
                                                 EventRow activeEvent,
                                                 EventRow correlatedUnknown,
                                                 boolean hasCorrelatedActive,
                                                 boolean hasCorrelatedEnded) {
        if (!Boolean.FALSE.equals(sig.active())) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.INVALID_BOOLEAN,
                "INACTIVE signal requires active=false");
        }

        // P1-3: Late INACTIVE referencing an already-ENDED correlation_key must be rejected with zero DB mutations.
        if (correlatedUnknown == null && !hasCorrelatedActive && hasCorrelatedEnded) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNMATCHED_RECOVERY,
                "late INACTIVE references an already-ENDED correlation_key");
        }

        // Case 3a (E20 & E26): Correlated UNKNOWN event A matched via correlation_key!
        if (correlatedUnknown != null) {
            if (!canResumeUnknownByCrossGapSequence(correlatedUnknown, sig)) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "closing UNKNOWN event requires correlation_key and cross-gap reset-safe sequence");
            }
            EndTimeOutcome endOutcome = computeEndTime(correlatedUnknown, sig.occurredAt());
            EventRow endedA = new EventRow(
                correlatedUnknown.eventId(),
                correlatedUnknown.sourceId(),
                correlatedUnknown.siteId(),
                correlatedUnknown.protocol(),
                correlatedUnknown.eventType(),
                correlatedUnknown.deviceId(),
                correlatedUnknown.channelId(),
                correlatedUnknown.channelRef(),
                correlatedUnknown.deviceName(),
                correlatedUnknown.channelName(),
                correlatedUnknown.sourceKey(),
                correlatedUnknown.originalType(),
                correlatedUnknown.eventMode(),
                DeviceEventStatusEnum.ENDED.name(),
                correlatedUnknown.revision() + 1,
                null,
                correlatedUnknown.occurredAt(),
                correlatedUnknown.receivedAt(),
                sig.receivedAt(),
                endOutcome.newLastObservedAt(),
                endOutcome.newEndedAt(),
                correlatedUnknown.searchAt(),
                correlatedUnknown.description(),
                correlatedUnknown.sourceLevel(),
                correlatedUnknown.correlationKey(),
                sig.sourceSequence(),
                sig.sequenceScope(),
                endOutcome.effectiveOrderAt()
            );

            EventSourceStateRow nextSource;
            if (activeEvent != null) {
                // E26: Event B is still ACTIVE! Keep baseline_active = 1, continuity = LIVE, and DO NOT regress source watermark!
                nextSource = new EventSourceStateRow(
                    existingSource.sourceId(), existingSource.siteId(), existingSource.protocol(), existingSource.eventType(),
                    existingSource.deviceId(), existingSource.channelId(), existingSource.channelRef(),
                    existingSource.registrationId(), existingSource.channelRegistrationId(),
                    existingSource.sourceFingerprint(), existingSource.sourceIdentity(),
                    existingSource.dedupStrategy(),
                    CONTINUITY_LIVE,
                    1,
                    existingSource.captureEpoch(),
                    existingSource.lastSequence(),
                    existingSource.sequenceScope(),
                    existingSource.lastOrderAt(),
                    existingSource.gapReason(),
                    existingSource.gapAt(),
                    existingSource.stateVersion() + 1,
                    sig.receivedAt()
                );
            } else {
                // The recovery can follow the LIVE snapshot by time even if its old counter
                // cannot replace the retained high-water mark. Keep these decisions separate.
                String endedAt = endOutcome.effectiveOrderAt();
                boolean advancesOrder = advancesCurrentObservation(existingSource, sig, endedAt);
                boolean replacesCounter = advancesOrder && !staleSequence(sig.retainedSequence(), sig.sourceSequence());
                int baseline = !advancesOrder && CONTINUITY_LIVE.equals(existingSource.continuity())
                    && Integer.valueOf(1).equals(existingSource.baselineActive()) ? 1 : 0;
                nextSource = buildLiveSource(
                    sig, existingSource, existingSource.sourceId(), baseline,
                    replacesCounter ? sig.sourceSequence() : existingSource.lastSequence(),
                    replacesCounter ? sig.sequenceScope() : existingSource.sequenceScope(),
                    replacesCounter || advancesOrder && CONTINUITY_LIVE.equals(existingSource.continuity())
                        ? endedAt : existingSource.lastOrderAt()
                );
            }

            // P1-1: Preserve signal's own clock-validated sig.occurredAt() in tb_event_signal.occurred_at.
            EventSignalRow signalRow = buildSignalRow(
                sig, existingSource.sourceId(), DeviceEventSignalOutcomeEnum.UPDATED, endedA.eventId(), endedA.revision(),
                sig.occurredAt());

            return new TransitionPlan(
                true, false, null, null,
                SourceAction.UPDATE, nextSource,
                EventAction.UPDATE, correlatedUnknown.status(), correlatedUnknown.revision(), endedA,
                signalRow, DeviceEventSignalOutcomeEnum.UPDATED,
                DeviceEventCommittedAppEvent.ChangeType.UPDATED,
                firstWarningCode(sig.warningCode(), endOutcome.warningCode()),
                firstWarningReason(sig.warningReason(), endOutcome.warningReason())
            );
        }

        // Case 3b: End current ACTIVE event.
        if (activeEvent != null) {
            if (sig.correlationKey() != null
                    && activeEvent.correlationKey() != null
                    && !sig.correlationKey().equals(activeEvent.correlationKey())) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNMATCHED_RECOVERY,
                    "INACTIVE correlation_key does not match currently ACTIVE event");
            }
            OrderComparison sourceCmp = compareAgainstWatermark(
                existingSource.lastSequence(), existingSource.sequenceScope(), existingSource.lastOrderAt(),
                sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
            if (sourceCmp != OrderComparison.NEWER) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "INACTIVE signal does not advance source order watermark");
            }
            OrderComparison eventCmp = compareAgainstWatermark(
                activeEvent.lastSequence(), activeEvent.sequenceScope(), activeEvent.lastOrderAt(),
                sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
            if (eventCmp != OrderComparison.NEWER) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "INACTIVE signal does not advance active event order watermark");
            }

            EndTimeOutcome endOutcome = computeEndTime(activeEvent, sig.occurredAt());
            EventRow ended = new EventRow(
                activeEvent.eventId(),
                activeEvent.sourceId(),
                activeEvent.siteId(),
                activeEvent.protocol(),
                activeEvent.eventType(),
                activeEvent.deviceId(),
                activeEvent.channelId(),
                activeEvent.channelRef(),
                activeEvent.deviceName(),
                activeEvent.channelName(),
                activeEvent.sourceKey(),
                activeEvent.originalType(),
                activeEvent.eventMode(),
                DeviceEventStatusEnum.ENDED.name(),
                activeEvent.revision() + 1,
                null,
                activeEvent.occurredAt(),
                activeEvent.receivedAt(),
                sig.receivedAt(),
                endOutcome.newLastObservedAt(),
                endOutcome.newEndedAt(),
                activeEvent.searchAt(),
                activeEvent.description(),
                activeEvent.sourceLevel(),
                activeEvent.correlationKey(),
                sig.sourceSequence(),
                sig.sequenceScope(),
                endOutcome.effectiveOrderAt()
            );

            EventSourceStateRow nextSource = buildLiveSource(
                sig, existingSource, existingSource.sourceId(), 0,
                sig.sourceSequence(), sig.sequenceScope(), endOutcome.effectiveOrderAt());
            // P1-1: Preserve signal's own clock-validated sig.occurredAt() in tb_event_signal.occurred_at.
            EventSignalRow signalRow = buildSignalRow(
                sig, existingSource.sourceId(), DeviceEventSignalOutcomeEnum.UPDATED, ended.eventId(), ended.revision(),
                sig.occurredAt());

            return new TransitionPlan(
                true, false, null, null,
                SourceAction.UPDATE, nextSource,
                EventAction.UPDATE, activeEvent.status(), activeEvent.revision(), ended,
                signalRow, DeviceEventSignalOutcomeEnum.UPDATED,
                DeviceEventCommittedAppEvent.ChangeType.UPDATED,
                firstWarningCode(sig.warningCode(), endOutcome.warningCode()),
                firstWarningReason(sig.warningReason(), endOutcome.warningReason())
            );
        }

        // Case 3c: Unmatched recovery with no conflicting ACTIVE event -> update baseline to 0 & log UNMATCHED_RECOVERY.
        if (isStaleAfterGap(existingSource, sig)) {
            return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "INACTIVE does not advance the comparable pre-gap watermark");
        }
        if (existingSource != null && CONTINUITY_LIVE.equals(existingSource.continuity())) {
            OrderComparison cmp = compareAgainstWatermark(
                existingSource.lastSequence(), existingSource.sequenceScope(), existingSource.lastOrderAt(),
                sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
            if (cmp != OrderComparison.NEWER) {
                return TransitionPlan.rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                    "INACTIVE signal does not advance LIVE source watermark");
            }
        }

        String sourceId = existingSource != null ? existingSource.sourceId() : EventUtcTimestamps.newId32();
        SourceAction sourceAction = existingSource == null ? SourceAction.INSERT : SourceAction.UPDATE;
        EventSourceStateRow nextSource = buildLiveSource(
            sig, existingSource, sourceId, 0,
            sig.sourceSequence(), sig.sequenceScope(), sig.occurredAt());
        EventSignalRow signalRow = buildSignalRow(
            sig, sourceId, DeviceEventSignalOutcomeEnum.BASELINE, null, null, sig.occurredAt());

        return new TransitionPlan(
            true, false, null, null,
            sourceAction, nextSource,
            EventAction.NONE, null, null, null,
            signalRow, DeviceEventSignalOutcomeEnum.BASELINE, null,
            DeviceEventDiagnosticCode.UNMATCHED_RECOVERY,
            "recovery signal without matching ACTIVE or correlated UNKNOWN event updated source baseline"
        );
    }

    // -------------------------------------------------------------------------
    // Ordering & monotonic timestamp helpers
    // -------------------------------------------------------------------------

    /**
     * Deletion is a lower bound even when synchronization replaces the source watermark or the gap
     * began with a different reason. The source pre-gap snapshot alone is not such a deletion.
     */
    boolean blockedByDeletion(DeletionBounds removals, ValidatedSignal signal,
                              EventRow active, List<EventRow> correlated) {
        if (removals.orders().isEmpty()) {
            return false;
        }
        boolean unknown = correlated.stream().anyMatch(row -> DeviceEventStatusEnum.UNKNOWN.name().equals(row.status()));
        // An UNKNOWN movement can end on its own timeline. Its conflicting activation is rejected
        // by evaluateOnvifActive as MULTIPLE_ACTIVE (E26). Neither case can change the current slot.
        if (unknown && (signal.signalType() == DeviceSignalTypeEnum.INACTIVE
                || signal.signalType() == DeviceSignalTypeEnum.ACTIVE && active != null)) {
            return false;
        }
        var order = new ObservationOrder(signal.sourceSequence(), signal.sequenceScope(), signal.occurredAt());
        return blockedByDeletion(removals, order, unknown && signal.signalType() == DeviceSignalTypeEnum.ACTIVE);
    }

    boolean blockedByDeletion(DeletionBounds removals, ObservationOrder next, boolean resuming) {
        // A prior confirmed removal can disprove a later-looking activation in another scope.
        // It cannot prove that the input is newer than a subsequent observation lacking a clock.
        if (next.occurredAt() != null && removals.otherScopeClock() != null
                && next.occurredAt().compareTo(removals.otherScopeClock()) <= 0) {
            return true;
        }
        for (var removal : removals.orders()) {
            var comparison = compareAgainstWatermark(removal.lastSequence(), removal.sequenceScope(),
                removal.lastOrderAt(), next.sequence(), next.sequenceScope(), next.occurredAt());
            if (comparison == OrderComparison.STALE || comparison == OrderComparison.EQUAL_TIME_NO_SEQ
                    || resuming && comparison == OrderComparison.UNORDERABLE) {
                return true;
            }
        }
        return false;
    }

    private boolean advancesSource(EventSourceStateRow source, ValidatedSignal signal, String orderAt) {
        // Resuming or ending an older movement must not replace the live source with a
        // counter already superseded before the source switched to a different scope.
        return !staleSequence(signal.retainedSequence(), signal.sourceSequence())
            && advancesCurrentObservation(source, signal, orderAt);
    }

    private boolean advancesCurrentObservation(EventSourceStateRow source, ValidatedSignal signal, String orderAt) {
        var comparison = compareAgainstWatermark(source.lastSequence(), source.sequenceScope(), source.lastOrderAt(),
            signal.sourceSequence(), signal.sequenceScope(), orderAt);
        // A reset boundary allows a new scope but never erases proof of an already newer observation.
        return comparison == OrderComparison.NEWER
            || comparison == OrderComparison.UNORDERABLE && CONTINUITY_GAP.equals(source.continuity());
    }

    private boolean isStaleAfterGap(EventSourceStateRow source, ValidatedSignal signal) {
        if (source == null || !CONTINUITY_GAP.equals(source.continuity())) {
            return false;
        }
        // A gap permits a different reset boundary, never a demonstrably older observation.
        var cmp = compareAgainstWatermark(source.lastSequence(), source.sequenceScope(), source.lastOrderAt(),
            signal.sourceSequence(), signal.sequenceScope(), signal.occurredAt());
        return cmp == OrderComparison.STALE || cmp == OrderComparison.EQUAL_TIME_NO_SEQ;
    }

    private boolean canResumeUnknownByCrossGapSequence(EventRow unknownEvent, ValidatedSignal sig) {
        if (!sig.crossGapResetSafeSequence()) {
            return false;
        }
        if (sig.sourceSequence() == null || sig.sequenceScope() == null) {
            return false;
        }
        if (unknownEvent.lastSequence() == null || unknownEvent.sequenceScope() == null) {
            return false;
        }
        if (!unknownEvent.sequenceScope().equals(sig.sequenceScope())) {
            return false;
        }
        return codec.compareCanonicalSequences(sig.sourceSequence(), unknownEvent.lastSequence()) > 0;
    }

    private OrderComparison compareAgainstWatermark(String wmSeq,
                                                    String wmScope,
                                                    String wmOrderAt,
                                                    String inSeq,
                                                    String inScope,
                                                    String inOrderAt) {
        if (wmSeq == null && wmOrderAt == null) {
            return (inSeq != null || inOrderAt != null) ? OrderComparison.NEWER : OrderComparison.UNORDERABLE;
        }
        if (wmSeq != null && inSeq != null && wmScope != null && wmScope.equals(inScope)) {
            int cmp = codec.compareCanonicalSequences(inSeq, wmSeq);
            return cmp > 0 ? OrderComparison.NEWER : OrderComparison.STALE;
        }
        if (wmOrderAt != null && inOrderAt != null) {
            int cmp = inOrderAt.compareTo(wmOrderAt);
            if (cmp > 0) {
                return OrderComparison.NEWER;
            }
            if (cmp < 0) {
                return OrderComparison.STALE;
            }
            return OrderComparison.EQUAL_TIME_NO_SEQ;
        }
        return OrderComparison.UNORDERABLE;
    }

    private record TimeAdvance(
        String newLastObservedAt,
        boolean advanced,
        String effectiveOrderAt,
        DeviceEventDiagnosticCode warningCode,
        String warningReason
    ) {}

    private static boolean rolledBack(EventRow event, String incomingOccurredAt) {
        return event.occurredAt() != null && incomingOccurredAt.compareTo(event.occurredAt()) < 0
            || event.lastObservedAt() != null && incomingOccurredAt.compareTo(event.lastObservedAt()) < 0;
    }

    private static TimeAdvance computeActiveTimeAdvance(EventRow event, String incomingOccurredAt) {
        if (incomingOccurredAt == null) {
            return new TimeAdvance(event.lastObservedAt(), false, null, null, null);
        }
        if (rolledBack(event, incomingOccurredAt)) {
            return new TimeAdvance(
                event.lastObservedAt(), false, null,
                DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME,
                "device timestamp rolled back behind existing event timestamps"
            );
        }
        boolean strictlyAdvanced = event.lastObservedAt() == null
            || incomingOccurredAt.compareTo(event.lastObservedAt()) > 0;
        String nextObserved = strictlyAdvanced ? incomingOccurredAt : event.lastObservedAt();
        return new TimeAdvance(nextObserved, strictlyAdvanced, incomingOccurredAt, null, null);
    }

    private record EndTimeOutcome(
        String newLastObservedAt,
        String newEndedAt,
        String effectiveOrderAt,
        DeviceEventDiagnosticCode warningCode,
        String warningReason
    ) {}

    private static EndTimeOutcome computeEndTime(EventRow event, String incomingOccurredAt) {
        if (incomingOccurredAt == null) {
            return new EndTimeOutcome(event.lastObservedAt(), null, null, null, null);
        }
        if (rolledBack(event, incomingOccurredAt)) {
            return new EndTimeOutcome(
                event.lastObservedAt(), null, null,
                DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME,
                "recovery device timestamp rolled back behind event start or last observation"
            );
        }
        return new EndTimeOutcome(incomingOccurredAt, incomingOccurredAt, incomingOccurredAt, null, null);
    }

    private static EventSourceStateRow buildLiveSource(ValidatedSignal sig,
                                                       EventSourceStateRow existingSource,
                                                       String sourceId,
                                                       int baselineActive,
                                                       String nextSeq,
                                                       String nextScope,
                                                       String nextOrderAt) {
        if (existingSource == null) {
            return new EventSourceStateRow(
                sourceId, sig.siteId(), sig.protocol().name(), sig.eventType(),
                sig.deviceId(), sig.channelId(), sig.channelId() == null ? "" : sig.channelId(),
                sig.registrationId(), sig.channelRegistrationId(),
                sig.sourceFingerprint(), sig.sourceIdentity(),
                sig.dedupStrategy().wireValue(), CONTINUITY_LIVE, baselineActive,
                sig.captureEpoch(), nextSeq, nextScope, nextOrderAt,
                null, null, 1L, sig.receivedAt()
            );
        }
        return new EventSourceStateRow(
            existingSource.sourceId(), existingSource.siteId(), existingSource.protocol(), existingSource.eventType(),
            existingSource.deviceId(), existingSource.channelId(), existingSource.channelRef(),
            existingSource.registrationId(), existingSource.channelRegistrationId(),
            existingSource.sourceFingerprint(), existingSource.sourceIdentity(),
            existingSource.dedupStrategy(), CONTINUITY_LIVE, baselineActive,
            existingSource.captureEpoch(), nextSeq, nextScope, nextOrderAt,
            existingSource.gapReason(), existingSource.gapAt(),
            existingSource.stateVersion() + 1, sig.receivedAt()
        );
    }

    private static EventSignalRow buildSignalRow(ValidatedSignal sig,
                                                 String sourceId,
                                                 DeviceEventSignalOutcomeEnum outcome,
                                                 String eventId,
                                                 Long eventRevision,
                                                 String effectiveOccurredAt) {
        return new EventSignalRow(
            sig.signalId(),
            sourceId,
            sig.dedupKey(),
            sig.receivedAt(),
            outcome.name(),
            eventId,
            eventRevision,
            null,
            sig.signalType().name(),
            sig.activeAsBit(),
            sig.originalType(),
            effectiveOccurredAt,
            sig.subscriptionEpoch(),
            sig.sourceNotificationId(),
            sig.sourceEventId(),
            sig.sourceSequence(),
            sig.sequenceScope(),
            sig.attributesText()
        );
    }

    private static DeviceEventDiagnosticCode firstWarningCode(DeviceEventDiagnosticCode a,
                                                              DeviceEventDiagnosticCode b) {
        return a != null ? a : b;
    }

    private static String firstWarningReason(String a, String b) {
        return a != null ? a : b;
    }
}
