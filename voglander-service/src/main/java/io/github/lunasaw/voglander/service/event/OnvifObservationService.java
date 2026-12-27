package io.github.lunasaw.voglander.service.event;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalGapControl;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec.CodecValidationException;
import io.github.lunasaw.voglander.manager.event.DeviceEventClockValidator;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager.Deletion;
import io.github.lunasaw.voglander.manager.event.EventRegistrationSnapshot;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.MissedRecovery;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine.ObservationOrder;
import io.github.lunasaw.voglander.manager.event.OnvifSubscriptionManager;
import io.github.lunasaw.voglander.manager.event.OnvifSubscriptionManager.Position;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.TopicPolicy;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Notice;

/** Translate only lossless facts from a currently approved system PullPoint. */
@Service
public class OnvifObservationService {
    private static final String NAMESPACE = DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE;
    private static final Set<String> CREDENTIAL_KEYS = Set.of("user", "username", "usernametoken", "password",
        "passworddigest", "passwordtext", "passwd", "pwd", "secret", "clientsecret", "accesskey", "apikey",
        "xapikey", "secretkey", "privatekey", "token", "accesstoken", "refreshtoken", "authtoken", "authorization",
        "cookie", "credential", "credentials", "bearer", "basic", "securitytoken", "binarysecuritytoken");
    private static final Pattern CREDENTIAL_VALUE = Pattern.compile(
        "(?i)(://|[<>]|[^/@\\s:]+:[^/@\\s]*@|^\\s*(?:basic|bearer)\\s|(?:^|[?&;\\s])(?:password(?:text|digest)?|"
            + "(?:access|refresh|auth)[_-]?token|token|(?:x[_-]?)?api[_-]?key|client[_-]?secret|username)\\s*=)");

    private final OnvifV1IngestionGate gate;
    private final OnvifSubscriptionManager ownership;
    private final DeviceEventManager writer;
    private final DeviceEventCanonicalCodec codec;
    private final DeviceEventClockValidator time;
    private final DeviceEventDiagnostics diagnostics;

    public OnvifObservationService(OnvifV1IngestionGate gate, OnvifSubscriptionManager ownership,
                                    DeviceEventManager writer, DeviceEventCanonicalCodec codec,
                                    DeviceEventClockValidator time, DeviceEventDiagnostics diagnostics) {
        this.gate = gate;
        this.ownership = ownership;
        this.writer = writer;
        this.codec = codec;
        this.time = time;
        this.diagnostics = diagnostics;
    }

    DeviceSignalIngestResult receive(Target target, SubscriptionPermit permit, String name,
                                     Notice notice, Instant receivedAt, BooleanSupplier admission) {
        return receive(target, permit, name, notice, receivedAt, admission, new Delivery(List.of()), List.of()).get(0);
    }

    /** A single received batch. A confirmed conflict fences later observations of that exact property. */
    static final class Delivery {
        private final List<MissedRecovery> missed;
        private final Set<String> interrupted = new HashSet<>();
        private boolean lostFence;
        private boolean rotated;

        boolean rotated() {
            return rotated;
        }

        boolean lostFence() {
            return lostFence;
        }

        Delivery(List<MissedRecovery> missed) {
            this.missed = new ArrayList<>(missed);
        }

        List<MissedRecovery> unresolved() {
            return List.copyOf(missed);
        }

        boolean needsSynchronization() {
            return !interrupted.isEmpty();
        }
    }

    List<DeviceSignalIngestResult> receive(Target target, SubscriptionPermit permit, String name, Notice notice,
                                            Instant receivedAt, BooleanSupplier admission, Delivery delivery,
                                            List<Notice> tail) {
        Objects.requireNonNull(permit);
        Objects.requireNonNull(receivedAt);
        try {
            var binding = gate.approved(target).orElseThrow(() -> invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT));
            if (permit.state() != SubscriptionPermit.State.ACTIVE || !permit.policyDigest().equals(target.digest(codec))
                    || !permit.registrationId().equals(target.registrationId()) || !permit.siteId().equals(binding.device().siteId())
                    || permit.authVersion() != target.authVersion() || !admission.getAsBoolean()
                    || !ownership.current(permit)) {
                throw invalid(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
            }
            // Re-check the approved routing inside the parent registration lock, including on commit.
            BooleanSupplier current = () -> admission.getAsBoolean() && gate.approved(target).isPresent();
            var decoded = decode(target, permit, name, notice, receivedAt, binding);
            if (delivery.interrupted.contains(decoded.fingerprint())) {
                throw invalid(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION);
            }
            if (decoded.gap() != null) {
                var group = new ArrayList<Deletion>();
                group.add(decoded.deletion());
                if (!decoded.position().gap()) {
                    // Validate sibling controls while the original delivery generation is still current.
                    for (Notice item : tail) {
                        if (!DeviceEventCanonicalCodec.ONVIF_OP_DELETED.equals(item.operation())) {
                            continue;
                        }
                        try {
                            var next = decode(target, permit, name, item, receivedAt, binding);
                            if (!delivery.interrupted.contains(next.fingerprint())) {
                                group.add(next.deletion());
                            }
                        } catch (CodecValidationException ignored) {
                            // Malformed controls remain part of the fenced tail and cannot affect another source.
                        }
                    }
                }
                var batch = writer.recordDeletions(group, permit, current);
                delivery.lostFence = batch.lostFence();
                delivery.rotated = batch.rotated();
                var results = batch.results();
                for (int i = 0; i < results.size(); i++) {
                    if (results.get(i).status() == DeviceSignalIngestResult.Status.ACCEPTED) {
                        String property = group.get(i).fingerprint();
                        delivery.missed.removeIf(lost -> property.equals(lost.fingerprint()));
                    }
                }
                return results;
            }
            var recorded = writer.recordObservation(decoded.signal(), permit, current, delivery.missed);
            var result = recorded.result();
            delivery.missed.clear();
            delivery.missed.addAll(recorded.unresolved());
            if (result.status() == DeviceSignalIngestResult.Status.ACCEPTED && result.outcome() == null) {
                delivery.missed.removeIf(lost -> decoded.fingerprint().equals(lost.fingerprint()));
                delivery.interrupted.add(decoded.fingerprint());
            }
            return List.of(result);
        } catch (CodecValidationException rejected) {
            diagnostics.record(rejected.diagnosticCode(), permit.siteId(), permit.registrationId(), DeviceEventProtocolEnum.ONVIF,
                receivedAt.toEpochMilli(), null, null, null, rejected.safeReason());
            return List.of(DeviceSignalIngestResult.rejected(rejected.diagnosticCode(), rejected.safeReason()));
        }
    }

    private record Observation(String fingerprint, ResolvedEventSource source, Position position,
                               DeviceSignal signal, DeviceSignalGapControl gap, ObservationOrder order) {
        Deletion deletion() {
            return new Deletion(gap, fingerprint, position.stateVersion(), order);
        }

        @Override
        public String toString() {
            return "Observation[redacted]";
        }
    }

    private record NotificationKey(String fingerprint, String dedupKey) {
        NotificationKey(MissedRecovery fact) {
            this(fact.fingerprint(), fact.dedupKey());
        }
    }

    /** The tail remains fenced. Keep only unambiguous evidence on the continuing PullPoint. */
    void collectDiscarded(Target target, SubscriptionPermit previous, List<Notice> tail, Instant received,
                          Set<MissedRecovery> facts) {
        if (tail.isEmpty()) {
            return;
        }
        var binding = gate.approved(target).orElseThrow(() -> invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT));
        var keys = new HashSet<NotificationKey>();
        for (Notice notice : tail) {
            if (!DeviceEventCanonicalCodec.ONVIF_OP_CHANGED.equals(notice.operation())
                    && !DeviceEventCanonicalCodec.ONVIF_OP_INITIALIZED.equals(notice.operation())) {
                continue;
            }
            try {
                var decoded = decode(target, previous, null, notice, received, binding);
                var signal = decoded.signal();
                if (decoded.position().gap() || signal == null) {
                    continue;
                }
                if (signal.signalType() == DeviceSignalTypeEnum.INACTIVE) {
                    writer.describeMissedRecovery(signal, decoded.source(), decoded.position().stateVersion(), previous)
                        .ifPresent(facts::add);
                } else if (signal.dedupStrategy() == DeviceEventDedupStrategyEnum.ID1) {
                    // Only id1 can reuse an INACTIVE key for a different operation or value.
                    String key = codec.encodeId1(signal.sourceNotificationScope(), signal.sourceNotificationId()).sha256Hex();
                    keys.add(new NotificationKey(decoded.fingerprint(), key));
                }
            } catch (CodecValidationException ignored) {
                // An invalid discarded notification provides no evidence about an active event.
            }
        }
        // Equal retransmissions already collapsed in the set. Multiple remaining facts
        // with one key conflict, including those carried across a prior property fence.
        var disputed = new HashSet<NotificationKey>();
        for (var fact : facts) {
            var key = new NotificationKey(fact);
            if (!keys.add(key) && disputed.add(key)) {
                diagnostics.record(DeviceEventDiagnosticCode.DEDUP_FACT_CONFLICT, previous.siteId(),
                    previous.registrationId(), DeviceEventProtocolEnum.ONVIF, received.toEpochMilli(), null, null, null,
                    "conflicting fenced notification facts");
            }
        }
        if (!disputed.isEmpty()) {
            facts.removeIf(fact -> disputed.contains(new NotificationKey(fact)));
        }
    }

    private Observation decode(Target target, SubscriptionPermit token, String cameraName,
                               Notice notice, Instant received, EventRegistrationSnapshot binding) {
        checkBudget(notice);
        if (!NAMESPACE.equals(notice.namespaceUri())) {
            throw invalid(DeviceEventDiagnosticCode.UNKNOWN_NAMESPACE);
        }
        TopicPolicy rule = target.policy(notice.path());
        if (rule == null) {
            throw invalid(DeviceEventDiagnosticCode.UNKNOWN_TOPIC);
        }
        String property = DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION.equals(notice.path())
            ? DeviceEventCanonicalCodec.ONVIF_PROP_IS_MOTION : DeviceEventCanonicalCodec.ONVIF_PROP_STATE;
        Boolean value = codec.parseOnvifPropertyValues(notice.operation(), values(notice.data(), property));
        if (value == null && notice.data().stream().anyMatch(p -> p.name().equals("State") || p.name().equals("IsMotion"))) {
            throw invalid(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY);
        }
        var zones = new ArrayList<NameValuePair>();
        var sources = identity(notice.sources(), rule.sourceNames(), zones);
        var keys = identity(notice.keys(), rule.keyNames(), zones);
        notice.data().stream().filter(p -> p.name().equals("Zone")).forEach(zones::add);
        codec.encodeAttr1(zones);
        var source = resolve(target, binding, sources);
        var metadata = extensions(notice.data(), rule);
        var identity = codec.encodeSrc1(source.siteId(), DeviceEventProtocolEnum.ONVIF, source.registrationId(),
            source.deviceId(), source.channelRegistrationId(), source.channelId(), "motion.detected", NAMESPACE,
            notice.path(), sources, keys, property);
        Position position = ownership.position(token, identity.sha256Hex());
        if (value == null) {
            var order = deletionOrder(position, metadata, notice.deviceTime(), received, source);
            var gap = DeviceSignalGapControl.builder().siteId(source.siteId()).registrationId(source.registrationId())
                .deviceId(source.deviceId()).channelId(source.channelId()).channelRegistrationId(source.channelRegistrationId())
                .authVersion(source.authVersion()).topicNamespaceUri(NAMESPACE).topicLocalPath(notice.path())
                .stableSources(sources).stableKeys(keys).propertyName(property)
                .expectedCaptureEpoch(position.gap() ? position.captureEpoch() - 1 : position.captureEpoch())
                .subscriptionEpoch(token.epoch()).gapReason(DeviceEventGapReasonEnum.DELETED)
                .gapAt(time.formatUtc30(received)).build();
            return new Observation(identity.sha256Hex(), source, position, null, gap, order);
        }
        var type = DeviceEventCanonicalCodec.ONVIF_OP_INITIALIZED.equals(notice.operation())
            ? DeviceSignalTypeEnum.SNAPSHOT : value ? DeviceSignalTypeEnum.ACTIVE : DeviceSignalTypeEnum.INACTIVE;
        var signal = DeviceSignal.builder().protocol(DeviceEventProtocolEnum.ONVIF).siteId(source.siteId())
            .deviceId(source.deviceId()).channelId(source.channelId()).registrationId(source.registrationId())
            .channelRegistrationId(source.channelRegistrationId()).authVersion(source.authVersion())
            .deviceName(cameraName).topicNamespaceUri(NAMESPACE).topicLocalPath(notice.path())
            .signalType(type).active(value).propertyName(property).propertyOperation(notice.operation())
            .dedupStrategy(DeviceEventDedupStrategyEnum.fromWire(rule.strategy())).captureEpoch(position.captureEpoch())
            .subscriptionEpoch(token.epoch()).receivedAt(time.formatUtc30(received)).rawOccurredAt(notice.deviceTime())
            .stableSources(sources).stableKeys(keys).diagnosticAttributes(zones)
            .sourceNotificationId(metadata.id()).sourceNotificationScope(metadata.notificationScope())
            .sourceEventId(metadata.event()).correlationScope(metadata.correlationScope())
            .sourceSequence(metadata.sequence()).sequenceScope(metadata.scope())
            .crossGapResetSafeSequence(rule.resetSafe() && metadata.sequence() != null).build();
        return new Observation(identity.sha256Hex(), source, position, signal, null, null);
    }

    private static void checkBudget(Notice notice) {
        if (notice == null || notice.path() == null || notice.path().isEmpty()) {
            throw invalid(DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE);
        }
        int topicLength = characters(notice.path()) + characters(notice.namespaceUri()) + 1;
        if (topicLength > DeviceEventCanonicalCodec.MAX_ONVIF_TOPIC_LENGTH
                || notice.path().chars().filter(c -> c == '/').count() >= DeviceEventCanonicalCodec.MAX_ONVIF_TOPIC_SEGMENTS
                || notice.sources().size() > DeviceEventCanonicalCodec.MAX_ONVIF_SOURCES
                || notice.keys().size() > DeviceEventCanonicalCodec.MAX_ONVIF_KEYS
                || notice.data().size() > DeviceEventCanonicalCodec.MAX_ONVIF_ATTRIBUTES) {
            throw invalid(DeviceEventDiagnosticCode.OVERSIZE);
        }
        for (var pairs : List.of(notice.sources(), notice.keys(), notice.data())) {
            for (var pair : pairs) {
                if (characters(pair.name()) > 256 || characters(pair.value()) > 256) {
                    throw invalid(DeviceEventDiagnosticCode.OVERSIZE);
                }
                if (pair.name() == null || pair.name().isBlank() || pair.value() == null) {
                    throw invalid(DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE);
                }
                String key = pair.name().substring(pair.name().lastIndexOf(':') + 1)
                    .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
                if (CREDENTIAL_KEYS.contains(key) || CREDENTIAL_VALUE.matcher(pair.name()).find()
                        || CREDENTIAL_VALUE.matcher(pair.value()).find() || pair.name().indexOf(0) >= 0
                        || pair.value().indexOf(0) >= 0) {
                    throw invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT);
                }
            }
        }
    }

    private static int characters(String value) {
        return value == null ? 0 : value.codePointCount(0, value.length());
    }

    private static List<NameValuePair> identity(List<NameValuePair> pairs, List<String> names, List<NameValuePair> zones) {
        var retained = new ArrayList<NameValuePair>();
        var missing = new HashSet<>(names);
        for (var pair : pairs) {
            if ("Zone".equals(pair.name())) {
                zones.add(pair);
            } else if (names.contains(pair.name())) {
                retained.add(pair);
                missing.remove(pair.name());
            } else {
                throw invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT);
            }
        }
        if (!missing.isEmpty()) {
            throw invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT);
        }
        return retained;
    }

    private static ResolvedEventSource resolve(Target target, EventRegistrationSnapshot binding, List<NameValuePair> sources) {
        if (target.channels().isEmpty()) {
            return binding.device();
        }
        var tokens = values(sources, target.channels().get(0).name());
        if (tokens.size() != 1) {
            throw invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT);
        }
        var mapping = target.channels().stream().filter(c -> c.value().equals(tokens.get(0))).findFirst()
            .orElseThrow(() -> invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT));
        return binding.channels().stream().filter(c -> c.channelRegistrationId().equals(mapping.registrationId())
                && c.channelId().equals(mapping.channelId()) && c.authVersion() == mapping.authVersion()).findFirst()
            .orElseThrow(() -> invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT));
    }

    private record Extensions(String id, String notificationScope, String event, String correlationScope,
                              String sequence, String scope) {
        @Override
        public String toString() {
            return "Extensions[redacted]";
        }
    }

    private Extensions extensions(List<NameValuePair> data, TopicPolicy rule) {
        String id = single(data, "NotificationId");
        String idScope = single(data, "NotificationScope");
        String event = single(data, "EventId");
        String eventScope = single(data, "CorrelationScope");
        String sequence = single(data, "Sequence");
        String scope = single(data, "SequenceScope");
        if ((sequence == null) != (scope == null) || scope != null && !rule.sequenceScopes().contains(scope)) {
            throw invalid(DeviceEventDiagnosticCode.UNORDERED_INPUT);
        }
        if ((id == null) != (idScope == null) || id != null && !idScope.equals(rule.notificationScope())
                || (event == null) != (eventScope == null) || event != null && !eventScope.equals(rule.correlationScope())) {
            throw invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT);
        }
        if (id != null && id.isBlank() || event != null && event.isBlank()) {
            throw invalid(DeviceEventDiagnosticCode.SOURCE_DRIFT);
        }
        // Validate every supplied sequence, even when only time can order a cross-scope deletion.
        return new Extensions(id, idScope, event, eventScope, sequence == null ? null : codec.normalizeSequence(sequence), scope);
    }

    private ObservationOrder deletionOrder(Position position, Extensions metadata, String rawTime, Instant received,
                                           ResolvedEventSource source) {
        var timestamp = time.validateDeviceTime(rawTime, received, source.deviceTimeZone());
        String orderedAt = timestamp.isValid() ? timestamp.utc30() : null;
        int comparison;
        if (metadata.sequence() != null && metadata.scope().equals(position.sequenceScope())) {
            comparison = codec.compareCanonicalSequences(metadata.sequence(), position.sequence());
        } else if (position.orderAt() != null && orderedAt != null) {
            comparison = orderedAt.compareTo(position.orderAt());
        } else {
            throw invalid(DeviceEventDiagnosticCode.UNORDERED_INPUT);
        }
        if (comparison < 0 || comparison == 0 && !position.gap()) {
            throw invalid(DeviceEventDiagnosticCode.UNORDERED_INPUT);
        }
        return new ObservationOrder(metadata.sequence(), metadata.scope(), orderedAt);
    }

    private static String single(List<NameValuePair> pairs, String name) {
        var values = values(pairs, name);
        if (values.size() > 1) {
            throw invalid(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY);
        }
        return values.isEmpty() ? null : values.get(0);
    }

    private static List<String> values(List<NameValuePair> data, String key) {
        return data.stream().filter(p -> key.equals(p.name())).map(NameValuePair::value).toList();
    }

    private static CodecValidationException invalid(DeviceEventDiagnosticCode code) {
        return new CodecValidationException(code, "Rejected formal ONVIF property");
    }
}
