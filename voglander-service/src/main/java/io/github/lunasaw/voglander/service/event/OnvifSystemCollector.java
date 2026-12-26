package io.github.lunasaw.voglander.service.event;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult.Status;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit.State;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.MissedRecovery;
import io.github.lunasaw.voglander.manager.event.OnvifSubscriptionManager;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Lifetime;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Session;

/**
 * Drives one serial, bounded operation per turn. The scheduler never holds an HTTP request or
 * database transaction open between turns. No operator login, temporary subscription or alarm is used.
 */
@Service
public class OnvifSystemCollector {
    private static final Duration OWNER_TTL = Duration.ofSeconds(45);
    private static final Duration REQUESTED = Duration.ofMinutes(2);
    private static final Duration WAIT = Duration.ofSeconds(3);
    private static final Duration RENEW_AHEAD = Duration.ofSeconds(20);
    private static final Duration MIN_PULL_WINDOW = Duration.ofSeconds(10);
    private static final Duration NEXT = Duration.ofMillis(250);
    private static final int LIMIT = 32;
    private static final Duration DRAIN_WINDOW = Duration.ofSeconds(15);

    public enum Phase {
        IDLE, RECOVERING, ACTIVE, BACKOFF, STOPPED
    }

    public record Health(Phase phase, Instant lastSuccessfulPull, int consecutiveFailures,
                         long accepted, long duplicates, long rejected) {}

    private final OnvifV1IngestionGate gate;
    private final OnvifSubscriptionManager ownership;
    private final OnvifObservationService observations;
    private final DeviceEventCanonicalCodec codec;
    private final DeviceEventDiagnostics diagnostics;
    private final OnvifPullPoint provider;
    private final Supplier<Instant> clock;
    private final LongSupplier monotonic;

    @Autowired
    public OnvifSystemCollector(OnvifV1IngestionGate gate, OnvifSubscriptionManager ownership,
                               OnvifObservationService observations, DeviceEventCanonicalCodec codec,
                               DeviceEventDiagnostics diagnostics, OnvifPullPoint provider) {
        this(gate, ownership, observations, codec, diagnostics, provider, Instant::now, System::nanoTime);
    }

    public OnvifSystemCollector(OnvifV1IngestionGate gate, OnvifSubscriptionManager ownership,
                               OnvifObservationService observations, DeviceEventCanonicalCodec codec,
                               DeviceEventDiagnostics diagnostics, OnvifPullPoint provider,
                               Supplier<Instant> clock, LongSupplier monotonic) {
        this.gate = gate;
        this.ownership = ownership;
        this.observations = observations;
        this.codec = codec;
        this.diagnostics = diagnostics;
        this.provider = provider;
        this.clock = clock;
        this.monotonic = monotonic;
    }

    public Loop loop(Target target, BooleanSupplier running) {
        return new Loop(Objects.requireNonNull(target), Objects.requireNonNull(running));
    }

    int sweep(String siteId) {
        return gate.maintains(siteId) ? ownership.recoverExpired(8, LIMIT, OWNER_TTL) : 0;
    }

    private static final class Lost extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    public final class Loop implements AutoCloseable {
        private final Target target;
        private final BooleanSupplier running;
        private Session session;
        private SubscriptionPermit token;
        private Instant remoteAnchor;
        private long remoteAnchorTick;
        private long deadline;
        private boolean closed;
        private Health health = new Health(Phase.IDLE, null, 0, 0, 0, 0);
        private long accepted;
        private long duplicates;
        private long rejected;
        private List<MissedRecovery> missed = List.of();
        private String stage;

        private Loop(Target target, BooleanSupplier running) {
            this.target = target;
            this.running = running;
        }

        public synchronized Health health() {
            return health;
        }

        /** A worker must honor the returned delay. Only one operation is in flight for this registration. */
        public synchronized Duration cycle() {
            if (closed || !running.getAsBoolean()) {
                close();
                return OWNER_TTL;
            }
            try {
                stage = "approval";
                if (gate.approved(target).isEmpty()) {
                    return fail(DeviceEventGapReasonEnum.OBSERVATION_GAP, DeviceEventDiagnosticCode.SOURCE_DRIFT);
                }
                if (session == null) {
                    return establish();
                }
                var reason = session.interruption();
                if (reason != null) {
                    return fail(reason, DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
                }
                return pull();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return fail(DeviceEventGapReasonEnum.OBSERVATION_GAP, DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
            } catch (Lost lost) {
                var reason = running.getAsBoolean() ? DeviceEventGapReasonEnum.SUBSCRIPTION_LOST
                    : DeviceEventGapReasonEnum.OBSERVATION_GAP;
                return fail(reason, DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
            } catch (IOException | RuntimeException unavailable) {
                return fail(DeviceEventGapReasonEnum.SUBSCRIPTION_LOST, DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE);
            }
        }

        private Duration establish() throws IOException, InterruptedException {
            stage = "claim";
            if (token == null) {
                var binding = gate.approved(target).orElseThrow(Lost::new);
                var claim = ownership.claimForCollection(binding.device(), target.digest(codec), OWNER_TTL);
                if (claim.configurationMismatch()) {
                    return fail(DeviceEventGapReasonEnum.OBSERVATION_GAP, DeviceEventDiagnosticCode.SOURCE_DRIFT);
                }
                token = claim.permit().orElse(null);
                if (token == null) {
                    // Other nodes can legitimately hold this registration. Do not issue SOAP or log message data.
                    updateHealth(Phase.IDLE, null, 0);
                    return Duration.ofSeconds(5);
                }
            }
            stage = "recovery";
            token = ownership.advance(token, LIMIT, true).orElseThrow(Lost::new);
            if (token.state() == State.GAPPING) {
                updateHealth(Phase.RECOVERING, null, 0);
                return NEXT;
            }
            checkOwner();
            stage = "identity";
            session = provider.open(target);
            checkOwner();
            stage = "capabilities";
            int mask = session.capabilities() & target.topicMask();
            if (mask != target.topicMask()) {
                return fail(DeviceEventGapReasonEnum.SUBSCRIPTION_LOST, DeviceEventDiagnosticCode.UNKNOWN_TOPIC);
            }
            checkOwner();
            stage = "subscribe";
            long start = monotonic.getAsLong();
            Lifetime created = session.subscribe(REQUESTED);
            confirm(created, start, true);
            checkOwner();
            stage = "synchronize";
            session.synchronize();
            checkOwner();
            token = ownership.activate(token, mask, ttl()).orElseThrow(Lost::new);
            updateHealth(Phase.ACTIVE, null, health.consecutiveFailures());
            return NEXT;
        }

        private Duration pull() throws IOException, InterruptedException {
            stage = "before-pull";
            checkOwner();
            if (remaining().compareTo(RENEW_AHEAD) <= 0) {
                stage = "renew";
                long start = monotonic.getAsLong();
                Lifetime renewed = session.renew(REQUESTED);
                if (!withinDeadline()) {
                    throw new Lost();
                }
                confirm(renewed, start, true);
                checkOwner();
            }
            token = ownership.renew(token, ttl()).orElseThrow(Lost::new);
            stage = "pull";
            checkOwner();
            long start = monotonic.getAsLong();
            OnvifPullPoint.Batch batch;
            try {
                batch = session.pull(WAIT, LIMIT);
            } catch (OnvifPullPoint.RejectedBatch invalid) {
                checkOwner();
                return rejectBatch(invalid.code());
            }
            Instant received = clock.get();
            checkOwner();
            confirm(batch.lifetime(), start, false);
            if (batch.notices().size() + batch.rejected().size() > LIMIT) {
                return rejectBatch(DeviceEventDiagnosticCode.OVERSIZE);
            }
            var reason = session.interruption();
            if (reason != null) {
                return fail(reason, DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
            }
            stage = "decode";
            for (var code : batch.rejected()) {
                rejected++;
                report(code);
            }
            deliver(batch.notices(), received);
            updateHealth(Phase.ACTIVE, received, 0);
            return NEXT;
        }

        private void deliver(List<OnvifPullPoint.Notice> notices, Instant received) throws IOException, InterruptedException {
            var delivery = new OnvifObservationService.Delivery(missed);
            for (int index = 0; index < notices.size(); index++) {
                stage = "property";
                var notice = notices.get(index);
                var tail = notices.subList(index + 1, notices.size());
                var results = observations.receive(target, token, session.cameraName(), notice, received,
                    () -> accepting() && session.interruption() == null, delivery, tail);
                boolean rotated = results.get(0).status() == Status.ACCEPTED
                    && DeviceEventCanonicalCodec.ONVIF_OP_DELETED.equals(notice.operation());
                var previous = token;
                if (rotated) {
                    // Even a rejected sibling must check the committed successor, never the fenced old owner.
                    token = token.afterDeletion();
                }
                for (var result : results) {
                    if (result.status() == Status.RETRYABLE_FAILURE) {
                        throw new Lost();
                    }
                    if (result.status() == Status.REJECTED) {
                        rejected++;
                        if (result.diagnosticCode() == DeviceEventDiagnosticCode.STALE_SUBSCRIPTION) {
                            if (delivery.lostFence() || session.interruption() != null) throw new Lost();
                            checkOwner();
                        }
                    } else if (result.status() == Status.DUPLICATE) {
                        duplicates++;
                    } else {
                        accepted++;
                    }
                }
                if (rotated) {
                    // The transaction has fenced this delivery. Never replay its notifications as the successor.
                    int discarded = tail.size() - (results.size() - 1);
                    if (discarded > 0) {
                        rejected += discarded;
                        report(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
                    }
                    var unresolved = new LinkedHashSet<MissedRecovery>();
                    for (var fact : delivery.unresolved()) {
                        unresolved.add(fact.afterPropertyFence(previous, token));
                    }
                    unresolved.addAll(observations.discarded(target, previous, tail, received));
                    if (unresolved.size() > 256) {
                        // A new synchronization cannot safely resolve an unbounded history. Drain the session.
                        throw new Lost();
                    }
                    missed = List.copyOf(unresolved);
                    resynchronize();
                    return;
                }
            }
            missed = delivery.unresolved();
            if (delivery.needsSynchronization()) {
                resynchronize();
            }
        }

        private void resynchronize() throws IOException, InterruptedException {
            stage = "resynchronize";
            checkOwner();
            session.synchronize();
            checkOwner();
        }

        private void checkOwner() {
            if (!accepting() || gate.approved(target).isEmpty() || !ownership.current(token)) {
                throw new Lost();
            }
        }

        private boolean accepting() {
            return !closed && running.getAsBoolean() && !Thread.currentThread().isInterrupted() && withinDeadline();
        }

        private boolean withinDeadline() {
            return remoteAnchor == null || deadline - monotonic.getAsLong() > 0;
        }

        private Duration remaining() {
            return Duration.ofNanos(deadline - monotonic.getAsLong());
        }

        private Duration ttl() {
            var available = remaining();
            if (available.compareTo(MIN_PULL_WINDOW) < 0) {
                throw new Lost();
            }
            return available.compareTo(OWNER_TTL) < 0 ? available : OWNER_TTL;
        }

        /** Charge the entire network round trip against device lifetime. Pull never extends ownership. */
        private void confirm(Lifetime lifetime, long start, boolean mayExtend) {
            Instant end = Instant.parse(lifetime.termination());
            if (lifetime.current() != null && !lifetime.current().isBlank()) {
                var current = Instant.parse(lifetime.current());
                if (remoteAnchor != null && mayExtend && current.isBefore(remoteAnchor)) {
                    throw new Lost();
                }
                if (remoteAnchor == null || current.isAfter(remoteAnchor)) {
                    remoteAnchor = current;
                    remoteAnchorTick = start;
                }
            }
            if (remoteAnchor == null) {
                throw new Lost();
            }
            Duration span = Duration.between(remoteAnchor, end);
            if (span.isNegative() || span.isZero() || span.compareTo(Duration.ofHours(1)) > 0) {
                throw new Lost();
            }
            long proposed = remoteAnchorTick + span.toNanos();
            if (mayExtend || proposed - deadline < 0) {
                deadline = proposed;
            }
            if (!withinDeadline() || mayExtend && remaining().compareTo(MIN_PULL_WINDOW) < 0) {
                throw new Lost();
            }
        }

        private Duration rejectBatch(DeviceEventDiagnosticCode code) {
            // Bad input is not evidence of lost ownership. Keep the last confirmed deadline and
            // last successful pull. An expired subscription follows the ordinary loss path.
            var reason = session.interruption();
            if (reason != null) {
                return fail(reason, DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
            }
            rejected++;
            report(code);
            return backoff();
        }

        private Duration fail(DeviceEventGapReasonEnum reason, DeviceEventDiagnosticCode code) {
            report(code);
            release(reason);
            return backoff();
        }

        private Duration backoff() {
            int failures = Math.min(7, health.consecutiveFailures() + 1);
            updateHealth(Phase.BACKOFF, null, failures);
            return Duration.ofSeconds(Math.min(60L, 1L << (failures - 1)));
        }

        private void updateHealth(Phase phase, Instant lastPull, int failures) {
            health = new Health(phase, lastPull == null ? health.lastSuccessfulPull() : lastPull,
                failures, accepted, duplicates, rejected);
        }

        private void report(DeviceEventDiagnosticCode code) {
            diagnostics.record(code, token == null ? null : token.siteId(), target.registrationId(),
                DeviceEventProtocolEnum.ONVIF, clock.get().toEpochMilli(), null, null, null, "ONVIF " + stage);
        }

        private void release(DeviceEventGapReasonEnum reason) {
            var held = token;
            var connection = session;
            token = null;
            missed = List.of();
            session = null;
            remoteAnchor = null;
            boolean interrupted = Thread.interrupted();
            try {
                stage = "drain";
                if (held != null) {
                    var isolated = held.state() == State.GAPPING ? held : ownership.interrupt(held, reason).orElse(null);
                    // A single camera may have hundreds of live properties. Each short transaction
                    // still verifies the lease; an interrupted drain is resumable after expiry.
                    long drainStarted = System.nanoTime();
                    while (isolated != null && isolated.state() == State.GAPPING
                            && System.nanoTime() - drainStarted < DRAIN_WINDOW.toNanos()
                            && !Thread.currentThread().isInterrupted()) {
                        isolated = ownership.advance(isolated, LIMIT, false).orElse(null);
                    }
                    if (isolated == null || isolated.state() != State.RELEASED) {
                        report(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
                    }
                }
            } catch (RuntimeException incomplete) {
                report(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
            } finally {
                stage = "release";
                try {
                    if (connection != null) {
                        connection.close();
                    }
                } catch (InterruptedException cancelled) {
                    interrupted = true;
                    report(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
                } catch (IOException | RuntimeException unavailable) {
                    report(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                release(DeviceEventGapReasonEnum.OBSERVATION_GAP);
                updateHealth(Phase.STOPPED, null, health.consecutiveFailures());
            }
        }
    }
}
