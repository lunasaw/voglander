package io.github.lunasaw.voglander.manager.event;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.client.domain.event.DeviceEventDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventPageDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventQueryDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalGapControl;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.RegistrationStatus;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionWrite;
import io.github.lunasaw.voglander.client.service.event.DeviceSignalIngestPort;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ResourceTarget;
import io.github.lunasaw.voglander.client.service.event.EventSourceRegistry;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventModeEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventSignalOutcomeEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventStatusEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec.CodecValidationException;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec.EncodedValue;
import io.github.lunasaw.voglander.manager.event.DeviceEventClockValidator.ClockValidationResult;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.EventAction;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.MissedRecovery;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.ObservationOrder;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.SourceAction;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.TransitionPlan;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.ValidatedSignal;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.DeletionOrderRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventPageQuery;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventPageSlice;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSignalRow;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSourceStateRow;

/**
 * Transactional domain manager implementing {@link DeviceSignalIngestPort} and exposing
 * authorized read-only DTO queries for PR-5 ({@code voglander-service} / {@code voglander-web}).
 * <p>
 * Enforces:
 * <ul>
 *   <li>Post-lock active registration verification ({@code status == ACTIVE}, exact {@code authVersion})</li>
 *   <li>Fixed lock order: source row -> target event row(s) -> full signal row insert (never placeholder)</li>
 *   <li>Conditional updates checking affected rows == 1 (0 rows -> rollback &amp; retry)</li>
 *   <li>Up to 3 transaction retries with exponential backoff on deadlock / serialization / SQLite BUSY / unique-key race,
 *       with conflict re-reads executed strictly in a new transaction ({@code executeInNewWriteTransaction})</li>
 *   <li>{@code afterCommit} publication of {@link DeviceEventCommittedAppEvent} strictly on committed {@code CREATED}/{@code UPDATED}</li>
 * </ul>
 */
@Component
public class DeviceEventManager implements DeviceSignalIngestPort {

    private static final Logger log = LoggerFactory.getLogger(DeviceEventManager.class);
    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final long DEFAULT_INITIAL_BACKOFF_MS = 10L;

    @FunctionalInterface
    public interface BackoffSleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final DeviceEventStore store;
    private final EventSourceRegistry sourceRegistry;
    private final DeviceEventStateMachine stateMachine;
    private final DeviceEventCanonicalCodec codec;
    private final DeviceEventClockValidator clockValidator;
    private final DeviceEventDiagnostics diagnostics;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;
    private final int maxRetries;
    private final long initialBackoffMs;
    private final BackoffSleeper sleeper;

    @Autowired
    public DeviceEventManager(DeviceEventStore store,
                              EventSourceRegistry sourceRegistry,
                              DeviceEventStateMachine stateMachine,
                              DeviceEventCanonicalCodec codec,
                              DeviceEventClockValidator clockValidator,
                              DeviceEventDiagnostics diagnostics,
                              ApplicationEventPublisher eventPublisher) {
        this(store, sourceRegistry, stateMachine, codec, clockValidator, diagnostics, eventPublisher,
            Clock.systemUTC(), DEFAULT_MAX_RETRIES, DEFAULT_INITIAL_BACKOFF_MS, Thread::sleep);
    }

    public DeviceEventManager(DeviceEventStore store,
                              EventSourceRegistry sourceRegistry,
                              DeviceEventStateMachine stateMachine,
                              DeviceEventCanonicalCodec codec,
                              DeviceEventClockValidator clockValidator,
                              DeviceEventDiagnostics diagnostics,
                              ApplicationEventPublisher eventPublisher,
                              Clock clock,
                              int maxRetries,
                              long initialBackoffMs,
                              BackoffSleeper sleeper) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.sourceRegistry = Objects.requireNonNull(sourceRegistry, "sourceRegistry must not be null");
        this.stateMachine = Objects.requireNonNull(stateMachine, "stateMachine must not be null");
        this.codec = Objects.requireNonNull(codec, "codec must not be null");
        this.clockValidator = Objects.requireNonNull(clockValidator, "clockValidator must not be null");
        this.diagnostics = Objects.requireNonNull(diagnostics, "diagnostics must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be >= 0");
        }
        if (initialBackoffMs < 0) {
            throw new IllegalArgumentException("initialBackoffMs must be >= 0");
        }
        this.maxRetries = maxRetries;
        this.initialBackoffMs = initialBackoffMs;
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper must not be null");
    }

    // -------------------------------------------------------------------------
    // Inbound signal ingestion (with 3-retry exponential backoff)
    // -------------------------------------------------------------------------

    @Override
    public DeviceSignalIngestResult ingest(DeviceSignal signal) {
        return ingestWhileCurrent(signal, () -> true);
    }

    @Override
    public DeviceSignalIngestResult ingestWhileCurrent(DeviceSignal signal, BooleanSupplier admission) {
        return ingestSubscribed(signal, null, admission);
    }

    public DeviceSignalIngestResult ingestSubscribed(DeviceSignal signal, SubscriptionPermit permit,
                                                      BooleanSupplier admission) {
        return ingestSubscribed(signal, permit, admission, List.of());
    }

    /** Validate the fenced tail without replaying, admitting or persisting the old notification. */
    public Optional<MissedRecovery> describeMissedRecovery(DeviceSignal signal, ResolvedEventSource source,
                                                          long stateVersion, SubscriptionPermit previous) {
        if (signal.protocol() != DeviceEventProtocolEnum.ONVIF || signal.signalType() != DeviceSignalTypeEnum.INACTIVE
                || !Boolean.FALSE.equals(signal.active()) || signal.dedupStrategy() == null || stateVersion < 1
                || !previous.epoch().equals(signal.subscriptionEpoch())
                || !previous.registrationId().equals(source.registrationId())) {
            return Optional.empty();
        }
        var pre = precheckSignal(signal);
        if (!pre.ok()) {
            return Optional.empty();
        }
        var deviceTime = clockValidator.validateDeviceTime(signal.rawOccurredAt(), pre.receivedInstant(), source.deviceTimeZone());
        String occurredAt = deviceTime.isValid() ? deviceTime.utc30() : null;
        if (pre.normalizedSequence() == null && occurredAt == null) {
            return Optional.empty();
        }
        String key = computeDedupKeyStrict(signal.dedupStrategy(), signal, pre, occurredAt);
        return Optional.of(new MissedRecovery(pre.src1().sha256Hex(), key, pre.correlationKey(), pre.normalizedSequence(),
            pre.sequenceScope(), occurredAt, stateVersion, signal.captureEpoch(), previous.holderNodeId(),
            Math.incrementExact(previous.generation())));
    }

    public DeviceSignalIngestResult ingestSubscribed(DeviceSignal signal, SubscriptionPermit permit,
                                                      BooleanSupplier admission, List<MissedRecovery> missed) {
        return recordObservation(signal, permit, admission, missed).result();
    }

    public record RecordedObservation(DeviceSignalIngestResult result, List<MissedRecovery> unresolved) {
        public RecordedObservation {
            unresolved = List.copyOf(unresolved);
        }
    }

    /** A failed attempt can never consume, transfer or duplicate in-memory recovery evidence. */
    public RecordedObservation recordObservation(DeviceSignal signal, SubscriptionPermit permit,
                                                 BooleanSupplier admission, List<MissedRecovery> missed) {
        Objects.requireNonNull(admission, "admission");
        var witnesses = List.copyOf(missed);
        if (signal == null) {
            diagnostics.record(DeviceEventDiagnosticCode.SOURCE_DRIFT, null, null, null,
                clock.millis(), null, null, null, "signal is null");
            return new RecordedObservation(
                DeviceSignalIngestResult.rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, "signal is null"), witnesses);
        }

        PrecheckResult precheck = precheckSignal(signal);
        if (!precheck.ok()) {
            diagnostics.record(precheck.code(), signal.siteId(), signal.registrationId(), signal.protocol(),
                precheck.receivedTimeMs(), null, precheck.safeSequence(), precheck.safeScope(), precheck.reason());
            return new RecordedObservation(DeviceSignalIngestResult.rejected(precheck.code(), precheck.reason()), witnesses);
        }

        try {
            return executeWithRetries(() -> store.executeInNewWriteTransaction(() -> {
                List<MissedRecovery> pending = witnesses.isEmpty() ? List.of() : new ArrayList<>(witnesses);
                var result = ingestInTransaction(signal, precheck, admission, permit, pending);
                return new RecordedObservation(result, pending);
            }), "signal ingest", reason -> new RecordedObservation(DeviceSignalIngestResult.retryableFailure(reason), witnesses));
        } catch (SubscriptionLostException lost) {
            return new RecordedObservation(reject(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, signal.siteId(), signal.registrationId(),
                signal.protocol(), precheck.receivedTimeMs(), null, precheck.normalizedSequence(), precheck.sequenceScope(),
                "subscription unavailable or expired"), witnesses);
        } catch (IngressLostException lost) {
            return new RecordedObservation(reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, signal.siteId(), signal.registrationId(),
                signal.protocol(), precheck.receivedTimeMs(), null, precheck.normalizedSequence(), precheck.sequenceScope(),
                "ingress expired or disabled before commit"), witnesses);
        }
    }

    @Override
    public DeviceSignalIngestResult recordGap(DeviceSignalGapControl gapControl) {
        return recordGapSubscribed(gapControl, null, () -> true);
    }

    public DeviceSignalIngestResult recordGapSubscribed(DeviceSignalGapControl gapControl, SubscriptionPermit permit,
                                                        BooleanSupplier admission) {
        return recordGapSubscribed(gapControl, permit, admission, null);
    }

    /** A Deleted order check made by the adapter is valid only for the row it inspected. */
    public DeviceSignalIngestResult recordGapSubscribed(DeviceSignalGapControl gapControl, SubscriptionPermit permit,
                                                        BooleanSupplier admission, Long expectedStateVersion) {
        Objects.requireNonNull(admission, "admission");
        if (gapControl == null) {
            diagnostics.record(DeviceEventDiagnosticCode.SOURCE_DRIFT, null, null, null,
                clock.millis(), null, null, null, "gapControl is null");
            return DeviceSignalIngestResult.rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, "gapControl is null");
        }
        if (gapControl.gapReason() == null) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), clock.millis(), null, null, null, "gapReason is required");
        }
        Instant gapInstant;
        try {
            gapInstant = clockValidator.parseStrictUtc30(gapControl.gapAt());
        } catch (RuntimeException ex) {
            return reject(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME, gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), clock.millis(), null, null, null, "gapAt must be strict 30-char UTC timestamp");
        }
        long gapMs = clockValidator.toUnixMillisTruncated(gapControl.gapAt());
        if (gapControl.protocol() != DeviceEventProtocolEnum.ONVIF) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), gapMs, null, null, null, "gap control applies only to ONVIF sources");
        }
        try {
            validateOptionalText(gapControl.subscriptionEpoch(), 128, "subscriptionEpoch");
        } catch (CodecValidationException ex) {
            return reject(ex.diagnosticCode(), gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), gapMs, null, null, null, ex.safeReason());
        }

        String targetSourceId = gapControl.sourceId();
        String targetFingerprint = null;
        if (targetSourceId != null) {
            if (gapControl.gapReason() == DeviceEventGapReasonEnum.DELETED) {
                return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, gapControl.siteId(), gapControl.registrationId(),
                    gapControl.protocol(), gapMs, null, null, null, "Deleted requires the complete property identity");
            }
            if (!codec.isValidId32(targetSourceId)) {
                return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, gapControl.siteId(), gapControl.registrationId(),
                    gapControl.protocol(), gapMs, null, null, null, "sourceId must be 32-char lowercase hex");
            }
        } else {
            try {
                targetFingerprint = gapFingerprint(gapControl);
            } catch (CodecValidationException ex) {
                return reject(ex.diagnosticCode(), gapControl.siteId(), gapControl.registrationId(),
                    gapControl.protocol(), gapMs, null, null, null, ex.safeReason());
            }
        }

        final String finalSourceId = targetSourceId;
        final String finalFingerprint = targetFingerprint;
        final Instant finalGapInstant = gapInstant;
        try {
            return executeWithRetries(() -> store.executeInNewWriteTransaction(
                () -> recordGapInTransaction(gapControl, finalSourceId, finalFingerprint, gapMs, finalGapInstant,
                    permit, admission, expectedStateVersion, null)), "gap control");
        } catch (SubscriptionLostException lost) {
            return reject(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), gapMs, null, null, null, "gap subscription unavailable or expired");
        }
    }

    private String gapFingerprint(DeviceSignalGapControl control) {
        return codec.encodeSrc1(control.siteId(), control.protocol(), control.registrationId(),
            control.deviceId(), control.channelRegistrationId(), control.channelId(), control.eventType(),
            control.topicNamespaceUri(), control.topicLocalPath(), control.stableSources(), control.stableKeys(),
            control.propertyName()).sha256Hex();
    }

    /** A validated property control, never a substitute for a notification. */
    public record Deletion(DeviceSignalGapControl control, String fingerprint, long stateVersion, ObservationOrder order) {
        @Override
        public String toString() {
            return "Deletion[redacted]";
        }
    }

    /** A failed commit fence invalidates the session even if its old version becomes visible after rollback. */
    public record DeletionBatch(List<DeviceSignalIngestResult> results, boolean lostFence, boolean rotated) {}

    /** Commit independently identified property losses from one pull under a single delivery fence. */
    public DeletionBatch recordDeletions(List<Deletion> inputs, SubscriptionPermit permit, BooleanSupplier admission) {
        var controls = List.copyOf(inputs);
        if (controls.isEmpty() || controls.size() > 32 || permit.state() != SubscriptionPermit.State.ACTIVE) {
            throw new IllegalArgumentException("Invalid deletion group");
        }
        var first = controls.get(0).control();
        var instant = clockValidator.parseStrictUtc30(first.gapAt());
        for (var deletion : controls) {
            var gap = deletion.control();
            if (gap.sourceId() != null || gap.gapReason() != DeviceEventGapReasonEnum.DELETED
                    || gap.protocol() != DeviceEventProtocolEnum.ONVIF || !permit.siteId().equals(gap.siteId())
                    || !permit.registrationId().equals(gap.registrationId()) || !permit.epoch().equals(gap.subscriptionEpoch())
                    || !first.gapAt().equals(gap.gapAt()) || !gapFingerprint(gap).equals(deletion.fingerprint())
                    || deletion.stateVersion() < 1 || deletion.order() == null) {
                throw new IllegalArgumentException("Inconsistent deletion group");
            }
        }
        try {
            return executeWithRetries(() -> store.executeInNewWriteTransaction(
                () -> deleteInTransaction(controls, permit, admission, instant)), "property deletion",
                reason -> new DeletionBatch(List.of(DeviceSignalIngestResult.retryableFailure(reason)), false, false));
        } catch (SubscriptionLostException lost) {
            var stale = reject(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, first.siteId(), first.registrationId(),
                first.protocol(), instant.toEpochMilli(), null, null, null, "property deletion lost subscription");
            return new DeletionBatch(List.of(stale), true, false);
        }
    }

    private DeletionBatch deleteInTransaction(List<Deletion> controls, SubscriptionPermit permit,
                                              BooleanSupplier admission, Instant instant) {
        // Validate the entire delivery against the originally locked revisions. Only advances
        // made by earlier controls in this same transaction can move a sibling's expected version.
        var original = new HashMap<String, EventSourceStateRow>();
        controls.stream().map(Deletion::fingerprint).distinct().sorted()
            .forEach(key -> store.findSourceByFingerprintForUpdate(permit.siteId(), key)
                .ifPresent(row -> original.put(key, row)));
        var results = new ArrayList<DeviceSignalIngestResult>();
        var advances = new HashMap<String, Long>();
        boolean rotate = false;
        for (var deletion : controls) {
            var key = deletion.fingerprint();
            var initial = original.get(key);
            DeviceSignalIngestResult result;
            if (initial == null || initial.stateVersion() != deletion.stateVersion()) {
                result = reject(DeviceEventDiagnosticCode.UNORDERED_INPUT, permit.siteId(), permit.registrationId(),
                    DeviceEventProtocolEnum.ONVIF, instant.toEpochMilli(), null, null, null,
                    "source advanced before deletion batch");
            } else {
                long expected = initial.stateVersion() + advances.getOrDefault(key, 0L);
                result = recordGapInTransaction(deletion.control(), null, key, instant.toEpochMilli(),
                    instant, permit, admission, expected, deletion.order());
                if (result.status() == DeviceSignalIngestResult.Status.ACCEPTED) {
                    advances.merge(key, 1L, Long::sum);
                    rotate |= DeviceEventStateMachine.CONTINUITY_LIVE.equals(initial.continuity());
                }
            }
            if (results.isEmpty() && result.status() != DeviceSignalIngestResult.Status.ACCEPTED) {
                // An ineffective first control must not consume the rest of the pull.
                return new DeletionBatch(List.of(result), false, false);
            }
            results.add(result);
        }
        // Updating proof in an existing gap does not create another interruption or fence siblings.
        if (rotate) {
            rotateBeforeCommit(permit);
        }
        return new DeletionBatch(List.copyOf(results), false, rotate);
    }

    // -------------------------------------------------------------------------
    // Read-only DTO queries for PR-5 (never leaks repository row types)
    // -------------------------------------------------------------------------

    public Optional<DeviceEventDTO> getAuthorizedEvent(String eventId, AuthorizedScope scope) {
        if (eventId == null || !codec.isValidId32(eventId) || scope == null) {
            return Optional.empty();
        }
        return store.findAuthorizedEventById(eventId, scope).map(this::toDto);
    }

    /**
     * Re-reads the immutable historical registration identity ({@code siteId}, {@code registrationId},
     * {@code channelRegistrationId}) from {@code tb_event_source_state} by {@code sourceId} for per-frame
     * SSE delivery authorization (§06).
     */
    public Optional<ResourceTarget> findSourceResourceTarget(String sourceId) {
        if (sourceId == null || !codec.isValidId32(sourceId)) {
            return Optional.empty();
        }
        return store.findSourceById(sourceId)
            .map(row -> new ResourceTarget(row.siteId(), row.registrationId(), row.channelRegistrationId()));
    }

    public DeviceEventPageDTO queryAuthorizedPage(DeviceEventQueryDTO query, AuthorizedScope scope) {
        Objects.requireNonNull(query, "query must not be null");
        String fromUtc30 = query.fromMs() == null ? null : clockValidator.formatUtc30(Instant.ofEpochMilli(query.fromMs()));
        String toUtc30 = query.toMs() == null ? null : clockValidator.formatUtc30(Instant.ofEpochMilli(query.toMs()));

        EventPageSlice slice = store.queryAuthorizedPage(new EventPageQuery(
            query.siteId(),
            scope,
            query.deviceId(),
            query.channelId(),
            query.protocol(),
            query.eventType(),
            query.eventMode(),
            query.status(),
            fromUtc30,
            toUtc30,
            query.page(),
            query.size()
        ));
        List<DeviceEventDTO> items = slice.items().stream().map(this::toDto).toList();
        return new DeviceEventPageDTO(items, slice.total(), query.page(), query.size());
    }

    // -------------------------------------------------------------------------
    // Internal transactional execution
    // -------------------------------------------------------------------------

    private record PrecheckResult(
        boolean ok,
        DeviceEventDiagnosticCode code,
        String reason,
        String signalId,
        Instant receivedInstant,
        long receivedTimeMs,
        String originalType,
        EncodedValue src1,
        String sourceKey,
        String correlationKey,
        String normalizedSequence,
        String sequenceScope,
        String attributesText,
        String safeSequence,
        String safeScope
    ) {
        static PrecheckResult fail(DeviceEventDiagnosticCode code, String reason, long receivedTimeMs,
                                   String safeSeq, String safeScope) {
            return new PrecheckResult(false, code, reason, null, null, receivedTimeMs,
                null, null, null, null, null, null, null, safeSeq, safeScope);
        }
    }

    private PrecheckResult precheckSignal(DeviceSignal signal) {
        long fallbackNowMs = clock.millis();
        if (signal.protocol() == null) {
            return PrecheckResult.fail(DeviceEventDiagnosticCode.SOURCE_DRIFT, "protocol is required", fallbackNowMs, null, null);
        }
        if (signal.signalType() == null) {
            return PrecheckResult.fail(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION, "signalType is required", fallbackNowMs, null, null);
        }
        if (signal.captureEpoch() < 1) {
            return PrecheckResult.fail(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION, "captureEpoch must be >= 1", fallbackNowMs, null, null);
        }

        Instant receivedInstant;
        long receivedMs;
        try {
            receivedInstant = clockValidator.parseStrictUtc30(signal.receivedAt());
            receivedMs = clockValidator.toUnixMillisTruncated(signal.receivedAt());
        } catch (RuntimeException ex) {
            return PrecheckResult.fail(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME,
                "receivedAt must be strict 30-char UTC nanosecond timestamp", fallbackNowMs, null, null);
        }

        String signalId = signal.signalId() == null ? EventUtcTimestamps.newId32() : signal.signalId();
        if (!codec.isValidId32(signalId)) {
            return PrecheckResult.fail(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                "signalId must be 32-char lowercase hex", receivedMs, null, null);
        }

        // Validate optional snapshot strings for NUL / blank / length bounds.
        try {
            validateOptionalText(signal.deviceName(), 255, "deviceName");
            if (signal.channelId() == null && signal.channelName() != null) {
                return PrecheckResult.fail(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                    "channelName must be null when channelId is null", receivedMs, null, null);
            }
            validateOptionalText(signal.channelName(), 255, "channelName");
            validateOptionalText(signal.description(), 1024, "description");
            validateOptionalText(signal.sourceLevel(), 64, "sourceLevel");
            validateOptionalText(signal.subscriptionEpoch(), 128, "subscriptionEpoch");
            validateOptionalText(signal.sourceNotificationId(), 256, "sourceNotificationId");
            validateOptionalText(signal.sourceNotificationScope(), 128, "sourceNotificationScope");
        } catch (CodecValidationException ex) {
            return PrecheckResult.fail(ex.diagnosticCode(), ex.safeReason(), receivedMs, null, null);
        }

        String normalizedSequence = null;
        String sequenceScope = null;
        if ((signal.sourceSequence() == null) != (signal.sequenceScope() == null)) {
            return PrecheckResult.fail(DeviceEventDiagnosticCode.UNORDERED_INPUT,
                "sourceSequence and sequenceScope must be paired", receivedMs, null, null);
        }
        if (signal.sourceSequence() != null) {
            try {
                normalizedSequence = codec.normalizeSequence(signal.sourceSequence());
                codec.validateIdentifier(signal.sequenceScope(), 128,
                    DeviceEventDiagnosticCode.UNORDERED_INPUT, "sequenceScope");
                sequenceScope = signal.sequenceScope();
            } catch (CodecValidationException ex) {
                return PrecheckResult.fail(ex.diagnosticCode(), ex.safeReason(), receivedMs, null, null);
            }
        }

        try {
            EncodedValue src1 = codec.encodeSrc1(
                signal.siteId(), signal.protocol(), signal.registrationId(),
                signal.deviceId(), signal.channelRegistrationId(), signal.channelId(),
                signal.eventType(), signal.topicNamespaceUri(), signal.topicLocalPath(),
                signal.stableSources(), signal.stableKeys(), signal.propertyName()
            );

            String canonicalOriginalType;
            String sourceKey;
            if (signal.protocol() == DeviceEventProtocolEnum.GB28181) {
                canonicalOriginalType = DeviceEventCanonicalCodec.GB_ORIGINAL_TYPE;
                if (signal.originalType() != null && !canonicalOriginalType.equals(signal.originalType())) {
                    return PrecheckResult.fail(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
                        "GB28181 originalType must equal canonical motion.detected form",
                        receivedMs, normalizedSequence, sequenceScope);
                }
                if (signal.signalType() != DeviceSignalTypeEnum.TRIGGER || signal.active() != null) {
                    return PrecheckResult.fail(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                        "GB28181 requires TRIGGER signal without boolean active",
                        receivedMs, normalizedSequence, sequenceScope);
                }
                sourceKey = null;
            } else {
                canonicalOriginalType = codec.validateOnvifTopicAndProperty(
                    signal.topicNamespaceUri(), signal.topicLocalPath(), signal.propertyName());
                if (signal.originalType() != null && !canonicalOriginalType.equals(signal.originalType())) {
                    return PrecheckResult.fail(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
                        "ONVIF originalType does not match canonical topic URI and local path",
                        receivedMs, normalizedSequence, sequenceScope);
                }
                String op = codec.validateOnvifPropertyOperation(signal.propertyOperation());
                if (DeviceEventCanonicalCodec.ONVIF_OP_DELETED.equals(op)) {
                    return PrecheckResult.fail(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                        "ONVIF Deleted must be submitted via recordGap control path",
                        receivedMs, normalizedSequence, sequenceScope);
                }
                if (DeviceEventCanonicalCodec.ONVIF_OP_INITIALIZED.equals(op)
                        && signal.signalType() != DeviceSignalTypeEnum.SNAPSHOT) {
                    return PrecheckResult.fail(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                        "ONVIF Initialized requires SNAPSHOT signalType",
                        receivedMs, normalizedSequence, sequenceScope);
                }
                if (DeviceEventCanonicalCodec.ONVIF_OP_CHANGED.equals(op)
                        && signal.signalType() != DeviceSignalTypeEnum.ACTIVE
                        && signal.signalType() != DeviceSignalTypeEnum.INACTIVE) {
                    return PrecheckResult.fail(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION,
                        "ONVIF Changed requires ACTIVE or INACTIVE signalType",
                        receivedMs, normalizedSequence, sequenceScope);
                }
                if (signal.subscriptionEpoch() == null || signal.subscriptionEpoch().isBlank()) {
                    return PrecheckResult.fail(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION,
                        "ONVIF stateful signal requires subscriptionEpoch",
                        receivedMs, normalizedSequence, sequenceScope);
                }
                sourceKey = codec.encodeSkey1(
                    signal.topicNamespaceUri(), signal.topicLocalPath(),
                    signal.stableSources(), signal.stableKeys(), signal.propertyName()).sha256Hex();
            }

            String correlationKey = null;
            if (signal.sourceEventId() != null || signal.correlationScope() != null) {
                if (signal.sourceEventId() != null && signal.correlationScope() != null) {
                    correlationKey = codec.encodeMove1(signal.correlationScope(), signal.sourceEventId()).sha256Hex();
                } else if (signal.sourceEventId() != null) {
                    codec.validateIdentifier(signal.sourceEventId(), 256,
                        DeviceEventDiagnosticCode.SOURCE_DRIFT, "sourceEventId");
                }
            }

            String attributesText = codec.encodeAttr1(signal.diagnosticAttributes());

            return new PrecheckResult(
                true, null, null, signalId, receivedInstant, receivedMs,
                canonicalOriginalType, src1, sourceKey, correlationKey,
                normalizedSequence, sequenceScope, attributesText,
                normalizedSequence, sequenceScope
            );
        } catch (CodecValidationException ex) {
            return PrecheckResult.fail(ex.diagnosticCode(), ex.safeReason(),
                receivedMs, normalizedSequence, sequenceScope);
        }
    }

    private static final class IngressLostException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class SubscriptionLostException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private void requireSubscription(Supplier<SubscriptionWrite> write, String epoch,
                                     Instant observation, BooleanSupplier admission) {
        Runnable check = () -> {
            var request = write.get();
            // The permit and both expiry checks share the database clock. Observation time is on the local node.
            if (!admission.getAsBoolean() || sourceRegistry.authorizeSubscription(request)
                    .filter(window -> request.permit() == null ? window.allows(epoch, observation) : window.current(epoch))
                    .isEmpty()) {
                throw new SubscriptionLostException();
            }
        };
        check.run();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                check.run();
            }
        });
    }

    private DeviceSignalIngestResult ingestInTransaction(DeviceSignal signal, PrecheckResult pre,
                                                         BooleanSupplier admission, SubscriptionPermit permit,
                                                         List<MissedRecovery> missed) {
        // 1. Check site configuration (fail-closed if siteId unavailable).
        Optional<String> siteOpt = sourceRegistry.currentSiteId();
        if (siteOpt.isEmpty()) {
            return reject(DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE,
                signal.siteId(), signal.registrationId(), signal.protocol(), pre.receivedTimeMs(),
                null, pre.normalizedSequence(), pre.sequenceScope(), "siteId is not configured");
        }
        if (!siteOpt.get().equals(signal.siteId())) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                signal.siteId(), signal.registrationId(), signal.protocol(), pre.receivedTimeMs(),
                null, pre.normalizedSequence(), pre.sequenceScope(), "signal siteId does not match configured siteId");
        }

        // 2. Fixed lock order step 1: lock source row (if it already exists).
        Optional<EventSourceStateRow> sourceOpt = store.findSourceByFingerprintForUpdate(
            signal.siteId(), pre.src1().sha256Hex());
        EventSourceStateRow existingSource = sourceOpt.orElse(null);

        // 3. Re-verify active registration AFTER locking source row (§02, §15 step 1).
        Optional<ResolvedEventSource> resolvedOpt = verifyActiveRegistration(
            signal.siteId(), signal.protocol(), signal.deviceId(), signal.channelId(),
            signal.registrationId(), signal.channelRegistrationId(), signal.authVersion());
        if (resolvedOpt.isEmpty()) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                signal.siteId(), signal.registrationId(), signal.protocol(), pre.receivedTimeMs(),
                null, pre.normalizedSequence(), pre.sequenceScope(),
                "registration is not ACTIVE or authVersion drifted");
        }
        ResolvedEventSource resolved = resolvedOpt.get();

        if (signal.protocol() == DeviceEventProtocolEnum.GB28181) {
            if (!admission.getAsBoolean()) {
                throw new IngressLostException();
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    if (!admission.getAsBoolean()) {
                        throw new IngressLostException();
                    }
                }
            });
        }

        // 4. Verify source identity verbatim & immutable dedup_strategy (§14, §15 step 2).
        DeviceEventDedupStrategyEnum effectiveStrategy;
        if (existingSource != null) {
            if (!existingSource.sourceIdentity().equals(pre.src1().canonicalText())
                    || !existingSource.registrationId().equals(signal.registrationId())
                    || !Objects.equals(existingSource.channelRegistrationId(), signal.channelRegistrationId())) {
                return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                    signal.siteId(), signal.registrationId(), signal.protocol(), pre.receivedTimeMs(),
                    null, pre.normalizedSequence(), pre.sequenceScope(),
                    "persisted source identity mismatch");
            }
            effectiveStrategy = DeviceEventDedupStrategyEnum.fromWire(existingSource.dedupStrategy());
            if (effectiveStrategy == null || !effectiveStrategy.isAllowedFor(signal.protocol())) {
                return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                    signal.siteId(), signal.registrationId(), signal.protocol(), pre.receivedTimeMs(),
                    null, pre.normalizedSequence(), pre.sequenceScope(),
                    "invalid persisted dedup_strategy");
            }
            if (signal.dedupStrategy() != null && signal.dedupStrategy() != effectiveStrategy) {
                return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                    signal.siteId(), signal.registrationId(), signal.protocol(), pre.receivedTimeMs(),
                    null, pre.normalizedSequence(), pre.sequenceScope(),
                    "signal dedupStrategy does not match immutable source dedup_strategy");
            }
        } else {
            effectiveStrategy = signal.dedupStrategy();
            if (effectiveStrategy == null || !effectiveStrategy.isAllowedFor(signal.protocol())) {
                return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                    signal.siteId(), signal.registrationId(), signal.protocol(), pre.receivedTimeMs(),
                    null, pre.normalizedSequence(), pre.sequenceScope(),
                    "missing or invalid dedupStrategy for protocol");
            }
        }

        if (signal.protocol() == DeviceEventProtocolEnum.GB28181) {
            String packetId = signal.channelId() == null ? signal.deviceId() : signal.channelId();
            if (!Objects.equals(packetId, signal.gbPacketDeviceId())
                    || !"5".equals(signal.gbAlarmMethod()) || !"2".equals(signal.gbAlarmType())) {
                return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, signal.siteId(), signal.registrationId(),
                    signal.protocol(), pre.receivedTimeMs(), null, null, null, "GB28181 alarm does not match the bound source");
            }
            if (effectiveStrategy == DeviceEventDedupStrategyEnum.ID1
                    && sourceRegistry.approvedGbNotificationScope(resolved)
                        .filter(scope -> scope.equals(signal.sourceNotificationScope())).isEmpty()) {
                return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, signal.siteId(), signal.registrationId(),
                    signal.protocol(), pre.receivedTimeMs(), null, null, null, "unapproved GB28181 notification scope");
            }
        }

        // 5. Check both epochs before deduplication. A replay cannot bypass a takeover.
        if (signal.protocol() == DeviceEventProtocolEnum.ONVIF) {
            if (signal.captureEpoch() != (existingSource == null ? 1L : existingSource.captureEpoch())) {
                throw new SubscriptionLostException();
            }
            SubscriptionWrite.Lookup lookup = existingSource == null
                ? new SubscriptionWrite.NewSource(pre.src1().sha256Hex())
                : new SubscriptionWrite.StoredSource(existingSource.sourceId(), pre.src1().sha256Hex());
            requireSubscription(() -> new SubscriptionWrite(permit, resolved, lookup, signal.topicLocalPath(),
                null, clock.instant()), signal.subscriptionEpoch(), pre.receivedInstant(), admission);
        }

        // 6. Validate device clock using frozen device timezone (§03, §14).
        ClockValidationResult clockResult = clockValidator.validateDeviceTime(
            signal.rawOccurredAt(), pre.receivedInstant(), resolved.deviceTimeZone());
        String occurredAtUtc30 = clockResult.isValid() ? clockResult.utc30() : null;
        DeviceEventDiagnosticCode clockWarningCode = null;
        String clockWarningReason = null;
        if (clockResult.isUntrusted()) {
            clockWarningCode = DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME;
            clockWarningReason = clockResult.reason();
        } else if (clockResult.status() == DeviceEventClockValidator.Status.ABSENT
                && signal.protocol() == DeviceEventProtocolEnum.GB28181
                && effectiveStrategy == DeviceEventDedupStrategyEnum.ID1) {
            // §02: Under id1 with missing AlarmTime, accept with occurredTime=null, timeSource=RECEIVED, and log UNTRUSTED_DEVICE_TIME.
            clockWarningCode = DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME;
            clockWarningReason = "GB28181 AlarmTime missing under id1 strategy";
        }

        // 7. Compute dedup_key strictly per locked dedup_strategy (NO fallback!).
        String dedupKey;
        try {
            dedupKey = computeDedupKeyStrict(effectiveStrategy, signal, pre, occurredAtUtc30);
        } catch (CodecValidationException ex) {
            return reject(ex.diagnosticCode(), signal.siteId(), signal.registrationId(), signal.protocol(),
                pre.receivedTimeMs(), null, pre.normalizedSequence(), pre.sequenceScope(), ex.safeReason());
        }

        ValidatedSignal validated = new ValidatedSignal(
            pre.signalId(),
            signal.protocol(),
            signal.siteId(),
            signal.deviceId(),
            signal.channelId(),
            signal.registrationId(),
            signal.channelRegistrationId(),
            signal.deviceName(),
            signal.channelId() == null ? null : signal.channelName(),
            signal.eventType(),
            pre.src1().sha256Hex(),
            pre.src1().canonicalText(),
            pre.sourceKey(),
            pre.originalType(),
            signal.signalType(),
            signal.active(),
            effectiveStrategy,
            dedupKey,
            signal.captureEpoch(),
            signal.subscriptionEpoch(),
            signal.receivedAt(),
            occurredAtUtc30,
            signal.sourceNotificationId(),
            signal.sourceEventId(),
            pre.correlationKey(),
            pre.normalizedSequence(),
            pre.sequenceScope(),
            retainedSequence(permit, existingSource, pre.sequenceScope()),
            signal.crossGapResetSafeSequence(),
            signal.description(),
            signal.sourceLevel(),
            pre.attributesText(),
            clockWarningCode,
            clockWarningReason
        );

        // 8. Dedup check on existing source (§14, §15 step 2, E24, D08).
        if (existingSource != null) {
            Optional<EventSignalRow> existingSigOpt = store.findSignalByDedupKey(existingSource.sourceId(), dedupKey);
            if (existingSigOpt.isPresent()) {
                return handleDuplicateSignal(existingSigOpt.get(), validated, existingSource.captureEpoch(), pre.receivedTimeMs());
            }
        }

        // 9. Fixed lock order step 2: lock target event rows (correlation_key + active_slot=1).
        EventRow activeEvent = null;
        List<EventRow> correlatedEvents = List.of();
        if (existingSource != null && signal.protocol() == DeviceEventProtocolEnum.ONVIF) {
            if (pre.correlationKey() != null) {
                correlatedEvents = store.findEventsByCorrelationKeyForUpdate(existingSource.sourceId(), pre.correlationKey());
            }
            activeEvent = store.findActiveEventBySourceForUpdate(existingSource.sourceId()).orElse(null);
            if (activeEvent != null && signal.signalType() == DeviceSignalTypeEnum.INACTIVE
                    && correlatedEvents.isEmpty() && store.hasUnknownEventForUpdate(existingSource.sourceId())) {
                return reject(DeviceEventDiagnosticCode.UNMATCHED_RECOVERY, signal.siteId(), signal.registrationId(),
                    signal.protocol(), pre.receivedTimeMs(), dedupKey, pre.normalizedSequence(), pre.sequenceScope(),
                    "recovery cannot distinguish active and unknown events");
            }
        }

        if (stateMachine.invalidTimeKey(validated, activeEvent, correlatedEvents)) {
            return reject(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME, signal.siteId(), signal.registrationId(),
                signal.protocol(), pre.receivedTimeMs(), dedupKey, pre.normalizedSequence(), pre.sequenceScope(),
                "rolled-back device time cannot identify a time-keyed observation");
        }
        // A fenced recovery has no committed first result to prefer. Neither contradictory fact
        // can be used later to prove a gap. Other keys on this property remain independent.
        if (!missed.isEmpty() && discardDisputedEvidence(missed, permit, existingSource, validated)) {
            return reject(DeviceEventDiagnosticCode.DEDUP_FACT_CONFLICT, signal.siteId(), signal.registrationId(),
                signal.protocol(), pre.receivedTimeMs(), dedupKey, pre.normalizedSequence(), pre.sequenceScope(),
                "fenced recovery and new observation disagree on the same notification key");
        }

        if (permit != null && existingSource != null && existingSource.gapReason() != null
                && stateMachine.blockedByDeletion(
                    store.findDeletionBoundsForUpdate(existingSource.sourceId(), validated.sequenceScope()),
                    validated, activeEvent, correlatedEvents)) {
            return reject(DeviceEventDiagnosticCode.UNORDERED_INPUT, signal.siteId(), signal.registrationId(),
                signal.protocol(), pre.receivedTimeMs(), dedupKey, pre.normalizedSequence(), pre.sequenceScope(),
                "observation does not advance a confirmed removal");
        }

        // 10. Evaluate state machine.
        if (permit != null && activeEvent != null && existingSource != null && !missed.isEmpty()) {
            for (var lost : missed) {
                if (!lost.currentFor(permit, existingSource)
                        || !stateMachine.confirmsLoss(validated, existingSource, activeEvent, lost)
                        || stateMachine.staleSequence(retainedSequence(permit, existingSource, lost.sequenceScope()),
                            lost.sequence())
                        || store.findSignalByDedupKey(existingSource.sourceId(), lost.dedupKey()).isPresent()) {
                    continue;
                }
                // Matching absent keys are not identity evidence when another movement is UNKNOWN.
                // Apply the same ambiguity veto as a directly delivered INACTIVE under the source lock.
                if (lost.correlationKey() == null && store.hasUnknownEventForUpdate(existingSource.sourceId())) {
                    continue;
                }
                // The discarded recovery may use a different sequence scope from the new snapshot.
                // It can prove a loss only if the same removal checks would have admitted it directly.
                if (existingSource.gapReason() != null && stateMachine.blockedByDeletion(
                        store.findDeletionBoundsForUpdate(existingSource.sourceId(), lost.sequenceScope()),
                        new ObservationOrder(lost.sequence(), lost.sequenceScope(), lost.occurredAt()), false)) {
                    continue;
                }
                var gap = stateMachine.evaluateGap(existingSource, activeEvent, validated.captureEpoch(),
                    DeviceEventGapReasonEnum.OBSERVATION_GAP, validated.receivedAt(),
                    new ObservationOrder(validated.sourceSequence(), validated.sequenceScope(), validated.occurredAt()));
                if (gap.accepted()) {
                    // The original batch has already been fenced. Only this property changes
                    // capture epoch. Other properties in the new synchronization remain admissible.
                    return persistGap(gap, existingSource, permit, false, validated.retainedSequence());
                }
            }
        }
        TransitionPlan plan = stateMachine.evaluateSignal(validated, existingSource, activeEvent, correlatedEvents);
        if (!plan.accepted()) {
            return reject(plan.diagnosticCode(), signal.siteId(), signal.registrationId(), signal.protocol(),
                pre.receivedTimeMs(), dedupKey, pre.normalizedSequence(), pre.sequenceScope(), plan.reason());
        }

        // 11. Persist source -> event -> full signal (checking affected rows == 1).
        // Check ambiguity while the pre-transition rows are still locked. In particular, ending
        // historical A must not retroactively identify an unlinked recovery as belonging to B.
        if (!missed.isEmpty()) {
            advanceEvidence(missed, permit, validated, existingSource, activeEvent, plan);
        }
        applySourceAction(plan, existingSource, permit, validated.retainedSequence());
        applyEventAction(plan);
        int sigRows = store.insertSignal(plan.signalToInsert());
        if (sigRows != 1) {
            throw new ConditionalUpdateZeroRowsException("insertSignal affected " + sigRows + " rows");
        }

        // 12. Emit non-blocking diagnostic warning strictly afterCommit (prevents retry double-counting).
        if (plan.postCommitWarningCode() != null) {
            registerAfterCommitWarning(
                plan.postCommitWarningCode(), signal.siteId(), signal.registrationId(),
                signal.protocol(), pre.receivedTimeMs(), dedupKey, pre.normalizedSequence(), pre.sequenceScope(),
                plan.postCommitWarningReason());
        }

        // 13. Register afterCommit SSE app event ONLY on committed CREATED or UPDATED!
        if (plan.publicChangeType() != null && plan.nextEvent() != null) {
            EventSourceStateRow src = plan.nextSource();
            EventRow ev = plan.nextEvent();
            registerAfterCommitEvent(new DeviceEventCommittedAppEvent(
                ev.eventId(), ev.eventType(), ev.revision(), plan.publicChangeType(),
                src.sourceId(), src.siteId(), src.registrationId(), src.channelRegistrationId()
            ));
        }

        return DeviceSignalIngestResult.accepted(
            plan.outcome(),
            plan.nextSource().sourceId(),
            plan.nextEvent() != null ? plan.nextEvent().eventId() : null,
            plan.nextEvent() != null ? plan.nextEvent().revision() : null,
            plan.nextEvent() != null ? plan.nextEvent().status() : null,
            plan.nextSource().captureEpoch(),
            plan.postCommitWarningCode(),
            plan.postCommitWarningReason()
        );
    }

    private static boolean discardDisputedEvidence(List<MissedRecovery> missed, SubscriptionPermit permit,
                                                    EventSourceStateRow source, ValidatedSignal signal) {
        return missed.removeIf(lost -> lost.currentFor(permit, source) && lost.conflictsWith(signal));
    }

    private void advanceEvidence(List<MissedRecovery> missed, SubscriptionPermit permit, ValidatedSignal signal,
                                 EventSourceStateRow source, EventRow active, TransitionPlan plan) {
        var iterator = missed.listIterator();
        while (iterator.hasNext()) {
            var lost = iterator.next();
            if (!lost.fingerprint().equals(signal.sourceFingerprint())) {
                continue;
            }
            if (lost.currentFor(permit, source) && !lost.dedupKey().equals(signal.dedupKey())
                    && stateMachine.remainsUnresolved(source, active, plan, lost)
                    && (lost.correlationKey() != null || !store.hasUnknownEventForUpdate(source.sourceId()))) {
                iterator.set(lost.afterObservation());
            } else {
                iterator.remove();
            }
        }
    }

    private DeviceSignalIngestResult recordGapInTransaction(DeviceSignalGapControl gapControl,
                                                            String targetSourceId,
                                                            String targetFingerprint,
                                                            long gapMs,
                                                            Instant gapInstant,
                                                            SubscriptionPermit permit,
                                                            BooleanSupplier admission,
                                                            Long expectedStateVersion,
                                                            ObservationOrder order) {
        Optional<String> siteOpt = sourceRegistry.currentSiteId();
        if (siteOpt.isEmpty()) {
            return reject(DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE,
                gapControl.siteId(), gapControl.registrationId(), gapControl.protocol(), gapMs,
                null, null, null, "siteId is not configured");
        }
        if (!siteOpt.get().equals(gapControl.siteId())) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                gapControl.siteId(), gapControl.registrationId(), gapControl.protocol(), gapMs,
                null, null, null, "gap siteId does not match configured siteId");
        }

        // Lock source row first.
        Optional<EventSourceStateRow> sourceOpt = targetSourceId != null
            ? store.findSourceByIdForUpdate(targetSourceId)
            : store.findSourceByFingerprintForUpdate(gapControl.siteId(), targetFingerprint);
        if (sourceOpt.isEmpty()) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                gapControl.siteId(), gapControl.registrationId(), gapControl.protocol(), gapMs,
                null, null, null, "source not found for gap control");
        }
        EventSourceStateRow existingSource = sourceOpt.get();

        if (expectedStateVersion != null && existingSource.stateVersion() != expectedStateVersion) {
            return reject(DeviceEventDiagnosticCode.UNORDERED_INPUT, gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), gapMs, null, null, null, "source advanced during gap ordering");
        }
        // Only a fenced recovery pass may close a retired generation. It must name the exact stored row.
        boolean recovery = permit != null && permit.state() == SubscriptionPermit.State.GAPPING
            && targetSourceId != null;
        if (!existingSource.siteId().equals(gapControl.siteId())
                || !existingSource.protocol().equals(gapControl.protocol().name())
                || !existingSource.deviceId().equals(gapControl.deviceId())
                || !Objects.equals(existingSource.channelId(), gapControl.channelId())
                || !existingSource.registrationId().equals(gapControl.registrationId())
                || !Objects.equals(existingSource.channelRegistrationId(), gapControl.channelRegistrationId())) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), gapMs, null, null, null, "gap control registration identity does not match source");
        }
        Optional<ResolvedEventSource> resolved = recovery
            ? sourceRegistry.resolveEventSourceForUpdate(existingSource.deviceId(), existingSource.channelId(),
                existingSource.registrationId(), existingSource.channelRegistrationId())
            : verifyActiveRegistration(existingSource.siteId(), DeviceEventProtocolEnum.ONVIF,
                existingSource.deviceId(), existingSource.channelId(), existingSource.registrationId(),
                existingSource.channelRegistrationId(), gapControl.authVersion());
        if (resolved.isEmpty() || resolved.get().authVersion() != gapControl.authVersion()) {
            return reject(DeviceEventDiagnosticCode.SOURCE_DRIFT, gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), gapMs, null, null, null, "gap registration unresolved or changed");
        }
        var lookup = new SubscriptionWrite.StoredSource(existingSource.sourceId(), existingSource.sourceFingerprint());
        requireSubscription(() -> new SubscriptionWrite(permit, resolved.get(), lookup, gapControl.topicLocalPath(),
            gapControl.gapReason(), clock.instant()), gapControl.subscriptionEpoch(), gapInstant, admission);

        // Lock active event row (if any).
        EventRow activeEvent = store.findActiveEventBySourceForUpdate(existingSource.sourceId()).orElse(null);

        TransitionPlan plan = stateMachine.evaluateGap(
            existingSource, activeEvent, gapControl.expectedCaptureEpoch(),
            gapControl.gapReason(), gapControl.gapAt(), order);
        if (plan.duplicate()) {
            return DeviceSignalIngestResult.duplicate(
                null, existingSource.sourceId(), null, null, existingSource.captureEpoch());
        }
        if (!plan.accepted()) {
            return reject(plan.diagnosticCode(), gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), gapMs, null, null, null, plan.reason());
        }

        String retained = order == null ? null : retainedSequence(permit, existingSource, order.sequenceScope());
        if (order != null && stateMachine.staleSequence(retained, order.sequence())) {
            return reject(DeviceEventDiagnosticCode.UNORDERED_INPUT, gapControl.siteId(), gapControl.registrationId(),
                gapControl.protocol(), gapMs, null, null, null, "removal does not advance its retained sequence scope");
        }
        if (order != null) {
            var previous = store.findDeletionBoundsForUpdate(existingSource.sourceId(), order.sequenceScope());
            if (stateMachine.blockedByDeletion(previous, order, false)) {
                return reject(DeviceEventDiagnosticCode.UNORDERED_INPUT, gapControl.siteId(), gapControl.registrationId(),
                    gapControl.protocol(), gapMs, null, null, null, "removal does not advance its retained order");
            }
            Long previousVersion = previous.orders().stream()
                .filter(row -> Objects.equals(row.sequenceScope(), order.sequenceScope()))
                .map(DeletionOrderRow::sourceVersion).findFirst().orElse(null);
            var next = new DeletionOrderRow(order.sequenceScope(), order.sequence(), order.occurredAt(),
                plan.nextSource().stateVersion());
            if (store.writeDeletionOrder(existingSource.sourceId(), next, previousVersion) != 1) {
                throw new ConditionalUpdateZeroRowsException("Cannot persist property deletion order");
            }
        }
        // Ordered deletions rotate once at the end of their transaction, after every property check.
        return persistGap(plan, existingSource, permit,
            order == null && gapControl.gapReason() == DeviceEventGapReasonEnum.DELETED, retained);
    }

    private DeviceSignalIngestResult persistGap(TransitionPlan plan, EventSourceStateRow existingSource,
                                                 SubscriptionPermit permit, boolean fenceBatch, String retained) {
        applySourceAction(plan, existingSource, permit, retained);
        applyEventAction(plan);
        if (fenceBatch) {
            rotateBeforeCommit(permit);
        }

        if (plan.publicChangeType() != null && plan.nextEvent() != null) {
            EventSourceStateRow src = plan.nextSource();
            EventRow ev = plan.nextEvent();
            registerAfterCommitEvent(new DeviceEventCommittedAppEvent(
                ev.eventId(), ev.eventType(), ev.revision(), plan.publicChangeType(),
                src.sourceId(), src.siteId(), src.registrationId(), src.channelRegistrationId()
            ));
        }

        return DeviceSignalIngestResult.accepted(
            null,
            plan.nextSource().sourceId(),
            plan.nextEvent() != null ? plan.nextEvent().eventId() : null,
            plan.nextEvent() != null ? plan.nextEvent().revision() : null,
            plan.nextEvent() != null ? plan.nextEvent().status() : null,
            plan.nextSource().captureEpoch(),
            null, null
        );
    }

    private void rotateBeforeCommit(SubscriptionPermit permit) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                if (!sourceRegistry.rotateAfterDeletion(permit)) {
                    throw new SubscriptionLostException();
                }
            }
        });
    }

    private Optional<ResolvedEventSource> verifyActiveRegistration(String siteId,
                                                                   DeviceEventProtocolEnum protocol,
                                                                   String deviceId,
                                                                   String channelId,
                                                                   String registrationId,
                                                                   String channelRegistrationId,
                                                                   long expectedAuthVersion) {
        if (expectedAuthVersion < 1) {
            return Optional.empty();
        }
        Optional<ResolvedEventSource> resolvedOpt = sourceRegistry.resolveEventSourceForUpdate(
            deviceId, channelId, registrationId, channelRegistrationId);
        if (resolvedOpt.isEmpty()) {
            return Optional.empty();
        }
        ResolvedEventSource resolved = resolvedOpt.get();
        if (resolved.status() != RegistrationStatus.ACTIVE
                || !resolved.siteId().equals(siteId)
                || !resolved.protocol().equals(protocol.name())
                || !resolved.deviceId().equals(deviceId)
                || !Objects.equals(resolved.channelId(), channelId)
                || !resolved.registrationId().equals(registrationId)
                || !Objects.equals(resolved.channelRegistrationId(), channelRegistrationId)
                || resolved.authVersion() != expectedAuthVersion) {
            return Optional.empty();
        }
        return Optional.of(resolved);
    }

    private String computeDedupKeyStrict(DeviceEventDedupStrategyEnum strategy,
                                         DeviceSignal signal,
                                         PrecheckResult pre,
                                         String occurredAtUtc30) {
        return switch (strategy) {
            case ID1 -> codec.encodeId1(signal.sourceNotificationScope(), signal.sourceNotificationId()).sha256Hex();
            case GB1 -> {
                if (occurredAtUtc30 == null) {
                    throw new CodecValidationException(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME,
                        "GB28181 gb1 dedup strategy rejects missing or untrusted AlarmTime");
                }
                yield codec.encodeGb1(signal.gbPacketDeviceId(), signal.gbSn(),
                    signal.gbAlarmMethod(), signal.gbAlarmType(), occurredAtUtc30).sha256Hex();
            }
            case ON1_SEQ -> {
                if (signal.active() == null) {
                    throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_BOOLEAN,
                        "on1-seq requires boolean active value");
                }
                yield codec.encodeOn1Seq(signal.propertyOperation(), signal.active(),
                    pre.sequenceScope(), pre.normalizedSequence()).sha256Hex();
            }
            case ON1_TIME -> {
                if (signal.active() == null) {
                    throw new CodecValidationException(DeviceEventDiagnosticCode.INVALID_BOOLEAN,
                        "on1-time requires boolean active value");
                }
                if (occurredAtUtc30 == null) {
                    throw new CodecValidationException(DeviceEventDiagnosticCode.UNTRUSTED_DEVICE_TIME,
                        "on1-time dedup strategy rejects missing or untrusted source time");
                }
                yield codec.encodeOn1Time(signal.propertyOperation(), signal.active(), occurredAtUtc30).sha256Hex();
            }
        };
    }

    private DeviceSignalIngestResult handleDuplicateSignal(EventSignalRow existingSig,
                                                           ValidatedSignal incoming,
                                                           long currentCaptureEpoch,
                                                           long receivedMs) {
        // §14 & E24 & D08: If details have already been cleared, guarantee pure (source_id, dedup_key) idempotency.
        if (existingSig.detailClearedAt() == null && hasDedupFactConflict(existingSig, incoming)) {
            return reject(DeviceEventDiagnosticCode.DEDUP_FACT_CONFLICT,
                incoming.siteId(), incoming.registrationId(), incoming.protocol(), receivedMs,
                incoming.dedupKey(), incoming.sourceSequence(), incoming.sequenceScope(),
                "duplicate dedup_key carries conflicting comparable signal facts");
        }
        return DeviceSignalIngestResult.duplicate(
            DeviceEventSignalOutcomeEnum.fromWire(existingSig.outcome()),
            existingSig.sourceId(),
            existingSig.eventId(),
            existingSig.eventRevision(),
            currentCaptureEpoch
        );
    }

    private static boolean hasDedupFactConflict(EventSignalRow existing, ValidatedSignal incoming) {
        return !Objects.equals(existing.signalType(), incoming.signalType().name())
            || !Objects.equals(existing.active(), incoming.activeAsBit())
            || !Objects.equals(existing.originalType(), incoming.originalType())
            || !Objects.equals(existing.occurredAt(), incoming.occurredAt())
            || !Objects.equals(existing.sourceNotificationId(), incoming.sourceNotificationId())
            || !Objects.equals(existing.sourceEventId(), incoming.sourceEventId())
            || !Objects.equals(existing.sourceSequence(), incoming.sourceSequence())
            || !Objects.equals(existing.sequenceScope(), incoming.sequenceScope());
    }

    private String retainedSequence(SubscriptionPermit permit, EventSourceStateRow source, String scope) {
        return permit == null || source == null || scope == null ? null
            : store.findSourceSequenceForUpdate(source.sourceId(), scope);
    }

    private void applySourceAction(TransitionPlan plan, EventSourceStateRow existingSource,
                                   SubscriptionPermit permit, String retained) {
        if (plan.sourceAction() == SourceAction.INSERT) {
            int inserted = store.insertSource(plan.nextSource());
            if (inserted != 1) {
                throw new ConditionalUpdateZeroRowsException("insertSource affected " + inserted + " rows");
            }
        } else if (plan.sourceAction() == SourceAction.UPDATE) {
            int updated = store.updateSourceConditional(
                existingSource.sourceId(),
                existingSource.stateVersion(),
                existingSource.captureEpoch(),
                existingSource.continuity(),
                plan.nextSource());
            if (updated != 1) {
                throw new ConditionalUpdateZeroRowsException("updateSourceConditional affected " + updated + " rows");
            }
        }
        // Retain only the source order actually advanced by this transition. In particular
        // a recovery of historical A while B is active cannot advance B's per-scope order.
        EventSourceStateRow next = plan.nextSource();
        if (permit == null || next == null || next.lastSequence() == null
                || existingSource != null && Objects.equals(next.sequenceScope(), existingSource.sequenceScope())
                    && Objects.equals(next.lastSequence(), existingSource.lastSequence())) {
            return;
        }
        if (stateMachine.staleSequence(retained, next.lastSequence())
                || store.writeSourceSequence(next.sourceId(), next.sequenceScope(), next.lastSequence(), retained) != 1) {
            throw new ConditionalUpdateZeroRowsException("Cannot retain subscription sequence");
        }
    }

    private void applyEventAction(TransitionPlan plan) {
        if (plan.eventAction() == EventAction.INSERT) {
            int inserted = store.insertEvent(plan.nextEvent());
            if (inserted != 1) {
                throw new ConditionalUpdateZeroRowsException("insertEvent affected " + inserted + " rows");
            }
        } else if (plan.eventAction() == EventAction.UPDATE) {
            int updated = store.updateEventConditional(
                plan.nextEvent().sourceId(),
                plan.nextEvent().eventId(),
                plan.expectedEventStatus(),
                plan.expectedEventRevision(),
                plan.nextEvent());
            if (updated != 1) {
                throw new ConditionalUpdateZeroRowsException("updateEventConditional affected " + updated + " rows");
            }
        }
    }

    private void registerAfterCommitEvent(DeviceEventCommittedAppEvent appEvent) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        eventPublisher.publishEvent(appEvent);
                    } catch (RuntimeException ex) {
                        // §06 & §15: Post-commit notification failure must never fail or roll back committed event.
                        log.warn("DeviceEventCommittedAppEvent listener threw after commit: eventId={}, revision={}",
                            appEvent.eventId(), appEvent.revision(), ex);
                    }
                }
            });
        }
    }

    private void registerAfterCommitWarning(DeviceEventDiagnosticCode code,
                                            String siteId,
                                            String registrationId,
                                            DeviceEventProtocolEnum protocol,
                                            long receivedTimeMs,
                                            String dedupKey,
                                            String sourceSequence,
                                            String sequenceScope,
                                            String reason) {
        Runnable emit = () -> diagnostics.record(
            code, siteId, registrationId, protocol, receivedTimeMs, dedupKey, sourceSequence, sequenceScope, reason);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    emit.run();
                }
            });
        } else {
            emit.run();
        }
    }

    private DeviceSignalIngestResult executeWithRetries(Supplier<DeviceSignalIngestResult> txWork, String operation) {
        return executeWithRetries(txWork, operation, DeviceSignalIngestResult::retryableFailure);
    }

    private <T> T executeWithRetries(Supplier<T> txWork, String operation, Function<String, T> exhausted) {
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                return txWork.get();
            } catch (RuntimeException ex) {
                if (!isRetryableConcurrencyError(ex)) {
                    throw ex;
                }
                if (attempt == maxRetries) {
                    log.warn("DeviceEvent {} exhausted {} retries due to concurrency/lock contention: {}",
                        operation, maxRetries, ex.getClass().getSimpleName());
                    return exhausted.apply(
                        "transaction concurrency retry limit (" + maxRetries + ") exceeded");
                }
                long delayMs = initialBackoffMs << attempt;
                if (delayMs > 0) {
                    try {
                        sleeper.sleep(delayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return exhausted.apply("interrupted during retry backoff");
                    }
                }
            }
        }
        return exhausted.apply("transaction retry limit exceeded");
    }

    static boolean isRetryableConcurrencyError(Throwable ex) {
        if (ex == null) {
            return false;
        }
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof ConditionalUpdateZeroRowsException
                    || cur instanceof ConcurrencyFailureException
                    || cur instanceof DuplicateKeyException) {
                return true;
            }
            // SQLite JDBC exposes 19 for every constraint through getErrorCode(). Its extended
            // result distinguishes a losing insert from FK, CHECK and NOT NULL violations.
            if (cur instanceof SQLiteException sqlite && (sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE
                    || sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_PRIMARYKEY)) {
                return true;
            }
            if (cur instanceof DataIntegrityViolationException && isUniqueConstraintFailure(cur)) {
                return true;
            }
            if (cur instanceof TransactionException && isTransientSqlLockOrDeadlock(cur.getCause())) {
                return true;
            }
            if (cur instanceof SQLException sqlEx && isTransientSqlException(sqlEx)) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean isUniqueConstraintFailure(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                int code = sqlEx.getErrorCode();
                if ("23505".equals(state) || code == 1062 || code == 2067 || code == 1555) {
                    return true;
                }
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("unique constraint") || lower.contains("duplicate entry")
                        || lower.contains("duplicate key")
                        || lower.contains("uq_es_identity")
                        || lower.contains("uq_sg_dedup")
                        || lower.contains("uq_ev_active")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean isTransientSqlLockOrDeadlock(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && isTransientSqlException(sqlEx)) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean isTransientSqlException(SQLException sqlEx) {
        String state = sqlEx.getSQLState();
        int code = sqlEx.getErrorCode();
        // PostgreSQL 40001/40P01, MySQL 1213/1205, SQLite SQLITE_BUSY (5) / SQLITE_LOCKED (6).
        if ("40001".equals(state) || "40P01".equals(state)
                || code == 1213 || code == 1205 || code == 5 || code == 6) {
            return true;
        }
        String msg = sqlEx.getMessage();
        if (msg != null) {
            String upper = msg.toUpperCase(java.util.Locale.ROOT);
            return upper.contains("SQLITE_BUSY") || upper.contains("SQLITE_LOCKED")
                || upper.contains("DATABASE IS LOCKED") || upper.contains("DEADLOCK")
                || upper.contains("SERIALIZATION FAILURE");
        }
        return false;
    }

    private DeviceSignalIngestResult reject(DeviceEventDiagnosticCode code,
                                            String siteId,
                                            String registrationId,
                                            DeviceEventProtocolEnum protocol,
                                            long receivedTimeMs,
                                            String dedupKey,
                                            String sourceSequence,
                                            String sequenceScope,
                                            String reason) {
        diagnostics.record(code, siteId, registrationId, protocol, receivedTimeMs,
            dedupKey, sourceSequence, sequenceScope, reason);
        return DeviceSignalIngestResult.rejected(code, reason);
    }

    private void validateOptionalText(String value, int maxLen, String fieldName) {
        if (value == null) {
            return;
        }
        if (value.isBlank()) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.SOURCE_DRIFT,
                fieldName + " must be null instead of blank");
        }
        codec.validateNoNul(value, DeviceEventDiagnosticCode.SOURCE_DRIFT, fieldName);
        if (value.length() > maxLen) {
            throw new CodecValidationException(DeviceEventDiagnosticCode.OVERSIZE,
                fieldName + " exceeds max length " + maxLen);
        }
    }

    private DeviceEventDTO toDto(EventRow row) {
        Long occurredTime = row.occurredAt() == null ? null : clockValidator.toUnixMillisTruncated(row.occurredAt());
        long receivedTime = clockValidator.toUnixMillisTruncated(row.receivedAt());
        long updatedTime = clockValidator.toUnixMillisTruncated(row.updatedAt());
        Long lastObservedTime = row.lastObservedAt() == null ? null : clockValidator.toUnixMillisTruncated(row.lastObservedAt());
        Long endedTime = row.endedAt() == null ? null : clockValidator.toUnixMillisTruncated(row.endedAt());
        DeviceEventModeEnum mode = DeviceEventModeEnum.fromWire(row.eventMode());
        DeviceEventStatusEnum status = DeviceEventStatusEnum.fromWire(row.status());
        Long durationMs = clockValidator.computeDurationMs(mode, status, occurredTime, endedTime);

        return new DeviceEventDTO(
            row.eventId(),
            row.eventType(),
            DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_NAME,
            row.eventMode(),
            row.status(),
            Long.toString(row.revision()),
            DeviceEventCommittedAppEvent.SOURCE_TYPE_DEVICE,
            row.protocol(),
            row.deviceId(),
            row.channelId(),
            row.deviceName(),
            row.channelName(),
            row.sourceKey(),
            row.originalType(),
            occurredTime,
            occurredTime != null
                ? DeviceEventCommittedAppEvent.TIME_SOURCE_DEVICE
                : DeviceEventCommittedAppEvent.TIME_SOURCE_RECEIVED,
            receivedTime,
            updatedTime,
            lastObservedTime,
            endedTime,
            durationMs,
            row.description(),
            row.sourceLevel()
        );
    }

    static final class ConditionalUpdateZeroRowsException extends RuntimeException {
        ConditionalUpdateZeroRowsException(String message) {
            super(message);
        }
    }
}
