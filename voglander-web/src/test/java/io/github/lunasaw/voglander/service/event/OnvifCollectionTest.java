package io.github.lunasaw.voglander.service.event;

import static org.junit.jupiter.api.Assertions.*;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult.Status;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Channel;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.TopicPolicy;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Notice;

class OnvifCollectionTest extends OnvifCollectionFixture {
    @Test
    void rejectPullQueuesThatCannotMeetTheLeaseWindowEvenOnSuccessfulEmptyCalls() {
        List<Target> many = java.util.stream.IntStream.rangeClosed(1, 64)
            .mapToObj(i -> new Target("camera-" + i, "%032x".formatted(i), 1, rule("on1-seq"), null, List.of()))
            .toList();
        assertThrows(IllegalArgumentException.class, () -> new OnvifCollectionProperties(true, "site", many, 2));
        assertEquals(64, new OnvifCollectionProperties(true, "site", many, 16).devices().size());
    }

    @Test
    void defaultOffAndExplicitSiteRegistrationVersionAndPolicyRequired() {
        assertFalse(new OnvifV1IngestionGate(diagnostics, local).isFormalOnvifV1Enabled());
        assertTrue(gate.checkEnablement("site", device.registrationId()).enabled());
        assertFalse(gate.checkEnablement("other", device.registrationId()).enabled());
        assertFalse(gate.checkEnablement("site", "a".repeat(32)).enabled());
        var changed = target(rule("on1-time"), null);
        assertTrue(gate.approved(changed).isEmpty());
        assertNotEquals(target.digest(codec), changed.digest(codec));
        assertThrows(IllegalArgumentException.class, () -> new OnvifCollectionProperties(true, "site", List.of(), 1));
        assertThrows(IllegalArgumentException.class, () -> new OnvifCollectionProperties(true, "site", List.of(target, target), 1));
        assertThrows(IllegalArgumentException.class, () -> new OnvifCollectionProperties(true, "site", List.of(target), 0));
        assertThrows(IllegalArgumentException.class, () -> rule("gb1"));
        assertThrows(IllegalArgumentException.class, () -> new TopicPolicy("id1", List.of(), List.of(), List.of(),
            null, null, false, true));
        assertThrows(IllegalArgumentException.class, () -> new TopicPolicy("on1-time", List.of(), List.of(), List.of(),
            null, null, false, false));
        assertThrows(IllegalArgumentException.class, () -> new TopicPolicy("on1-seq", List.of("Zone"), List.of(),
            List.of("seq"), null, null, true, false));
        start();
        assertEquals(Status.REJECTED, observations.receive(changed, permit, "camera", change("1", "true", null),
            now.get(), () -> true).status());
        registry.rotateDeviceRegistration("ONVIF", device.deviceId(), "replacement", ZoneOffset.UTC);
        assertFalse(gate.checkEnablement("site", device.registrationId()).enabled());
        assertEquals(Status.REJECTED, send(change("2", "true", null)).status());
        assertEquals(0, count("tb_event_signal"));
    }

    @Test
    void springBinderAndExactConfiguredAuthority() {
        String prefix = "voglander.event.onvif";
        var properties = new Binder(new MapConfigurationPropertySource(Map.of(
            prefix + ".enabled", "true", prefix + ".site-id", "site", prefix + ".workers", "2",
            prefix + ".devices[0].camera-id", "one",
            prefix + ".devices[0].registration-id", device.registrationId(),
            prefix + ".devices[0].auth-version", "1",
            prefix + ".devices[0].cell-motion.strategy", "on1-seq",
            prefix + ".devices[0].cell-motion.source-names[0]", "Rule",
            prefix + ".devices[0].cell-motion.sequence-scopes[0]", "seq-a"
        ))).bind(prefix, Bindable.of(OnvifCollectionProperties.class)).get();
        assertEquals(1, properties.devices().get(0).topicMask());
        assertTrue(new OnvifV1IngestionGate(diagnostics, local, registry, properties)
            .checkEnablement("site", device.registrationId()).enabled());
    }

    @Test
    void twoTopicsV1V1V2V3AndNewEventAfterEndWithNoReplayAcrossRestart() {
        configure(target(rule("on1-seq"), new TopicPolicy("on1-time", List.of("VideoSourceToken"),
            List.of(), List.of(), null, null, false, false)));
        start();
        var a = send(change("1", "true", "A"));
        assertEquals(Status.ACCEPTED, a.status(), a.reason());
        assertEquals(1L, a.eventRevision());
        assertEquals(Status.DUPLICATE, send(change("01", " 1\n", "A")).status());
        assertEquals(1, published.size());
        var updated = send(change("2", "true", "A"));
        assertEquals(2L, updated.eventRevision());
        var ended = send(change("3", "false", "A"));
        assertEquals(a.eventId(), ended.eventId());
        assertEquals(3L, ended.eventRevision());
        var persisted = events.findEventById(a.eventId()).orElseThrow();
        assertEquals("ENDED", persisted.status());
        assertEquals(time.formatUtc30(START.plusSeconds(3)), persisted.endedAt());
        assertEquals(2000L, time.toUnixMillisTruncated(persisted.endedAt()) - time.toUnixMillisTruncated(persisted.occurredAt()));
        assertEquals(3, published.size());
        var video = new Notice(TOPICS_NAMESPACE, VIDEO, "Changed", "2026-12-26T08:00:01+08:00",
            List.of(pair("VideoSourceToken", "primary")), List.of(), List.of(pair("State", "1")));
        var second = send(video);
        assertEquals(Status.ACCEPTED, second.status(), second.reason());
        assertNotEquals(a.sourceId(), second.sourceId());
        assertEquals(Status.DUPLICATE, send(new Notice(TOPICS_NAMESPACE, VIDEO, "Changed", "2026-12-26T00:00:01Z",
            video.sources(), List.of(), List.of(pair("State", "true")))).status());
        stop();
        connect();
        configure(target);
        start();
        assertEquals(Status.DUPLICATE, send(change("1", "true", "A")).status());
        assertEquals(3L, events.findEventById(a.eventId()).orElseThrow().revision());
        assertEquals(5, published.size());
        var next = send(change("4", "true", "B"));
        assertNotEquals(a.eventId(), next.eventId());
        assertEquals(1L, next.eventRevision());
        assertEquals(3, count("tb_event"));
        assertEquals(5, count("tb_event_signal"));
    }

    @Test
    void onlyDeclaredStablePairsDetermineSourceDuplicatesPreservedAndZoneOnlyDiagnostic() {
        configure(target(new TopicPolicy("on1-seq", List.of("Rule", "VideoSourceToken"), List.of("Rule"),
            List.of("seq-a"), null, null, false, false), null));
        start();
        var sources = new ArrayList<>(List.of(pair("Rule", "east"), pair("Rule", "north"),
            pair("VideoSourceToken", "main"), pair("Zone", "z1")));
        var keys = List.of(pair("Rule", "same"), pair("Rule", "same"));
        var first = new Notice(TOPICS_NAMESPACE, CELL, "Changed", START.toString(), sources, keys,
            List.of(pair("IsMotion", "true"), pair("Sequence", "1"), pair("SequenceScope", "seq-a")));
        var original = send(first);
        assertEquals(Status.ACCEPTED, original.status(), original.reason());
        Collections.reverse(sources);
        sources.set(0, pair("Zone", "z2"));
        var repeat = new Notice(TOPICS_NAMESPACE, CELL, "Changed", START.toString(), sources, keys, first.data());
        assertEquals(Status.DUPLICATE, send(repeat).status());
        String identity = events.findSourceById(original.sourceId()).orElseThrow().sourceIdentity();
        assertFalse(identity.contains("z1"));
        assertEquals(2, identity.split("same", -1).length - 1);
        assertTrue(db.queryForObject("SELECT attributes_text FROM tb_event_signal", String.class).contains("z1"));
        var different = new Notice(TOPICS_NAMESPACE, CELL, "Changed", START.toString(), sources, List.of(keys.get(0)), first.data());
        assertNotEquals(original.sourceId(), send(different).sourceId());
        assertEquals(2, count("tb_event_source_state"));
        rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT,
            new Notice(TOPICS_NAMESPACE, CELL, "Changed", START.toString(), List.of(), keys, first.data()));
        assertEquals(2, count("tb_event_signal"));
    }

    @Test
    void invalidInputsNeverWriteMoveBaselineOrLeakCredentials() {
        start();
        var n = change("1", "true", "A");
        rejected(DeviceEventDiagnosticCode.UNKNOWN_NAMESPACE,
            new Notice("urn:other", CELL, n.operation(), n.deviceTime(), n.sources(), List.of(), n.data()));
        rejected(DeviceEventDiagnosticCode.UNKNOWN_TOPIC,
            new Notice(TOPICS_NAMESPACE, VIDEO, n.operation(), n.deviceTime(), n.sources(), List.of(), n.data()));
        for (String value : List.of("False", "t rue", "TRUE", "  ")) {
            rejected(DeviceEventDiagnosticCode.INVALID_BOOLEAN, change("1", value, "A"));
        }
        rejected(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY, append(n, pair("IsMotion", "true")));
        rejected(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY, append(n, pair("Sequence", "1")));
        rejected(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION, cell("gate", null, "changed", "1", "1", "seq-a", null));
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, cell("gate", START.toString(), "Changed", "1", "1", "seq-other", null));
        rejected(DeviceEventDiagnosticCode.OVERSIZE,
            new Notice(TOPICS_NAMESPACE, CELL, n.operation(), n.deviceTime(), Collections.nCopies(65, pair("Rule", "gate")), List.of(), n.data()));
        rejected(DeviceEventDiagnosticCode.OVERSIZE, append(n, pair("Zone", "x".repeat(257))));
        rejected(DeviceEventDiagnosticCode.OVERSIZE,
            new Notice(TOPICS_NAMESPACE, CELL, n.operation(), n.deviceTime(), n.sources(), List.of(), Collections.nCopies(129, pair("Zone", "x"))));
        for (String key : List.of("Password", "PasswordDigest", "X-Api-Key", "client_secret", "wsse:Password", "UsernameToken")) {
            rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, append(n, pair(key, "DO-NOT-EXPOSE")));
        }
        rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, append(n, pair("Zone", "https://user:DO-NOT-EXPOSE@camera/")));
        assertFalse(diagnostics.recentRecords().toString().contains("DO-NOT-EXPOSE"));
        assertEquals(0, count("tb_event_source_state"));
        assertEquals(0, count("tb_event"));
        assertEquals(0, count("tb_event_signal"));
    }

    @Test
    void identityPolicyNeverFallsBackWhenIdsAreMissingAndUnorderedRecoveryDoesNotClose() {
        configure(target(rule("id1"), null));
        start();
        var raw = cell("entry", "not-a-time", "Changed", "1", "1", "seq-a", "A");
        assertEquals(Status.REJECTED, send(raw).status());
        assertEquals(Status.REJECTED, send(append(raw, pair("NotificationId", "one"), pair("NotificationScope", "other"))).status());
        var notice = append(raw, pair("NotificationId", "one"), pair("NotificationScope", "device-notices"));
        var result = send(notice);
        assertEquals(Status.ACCEPTED, result.status(), result.reason());
        assertNull(events.findEventById(result.eventId()).orElseThrow().occurredAt());
        var unordered = cell("entry", "not-a-time", "Changed", "0", null, null, "A");
        assertEquals(Status.REJECTED, send(append(unordered, pair("NotificationId", "two"),
            pair("NotificationScope", "device-notices"))).status());
        assertEquals("ACTIVE", events.findEventById(result.eventId()).orElseThrow().status());
        stop();
        connect();
        configure(target);
        start();
        assertEquals(Status.DUPLICATE, send(notice).status());
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, count("tb_event_source_state WHERE dedup_strategy='id1'"));
    }

    @Test
    void initializedOnlySetsBaselineAndLateActivationCannotReopenPastARecovery() {
        start();
        for (String seq : List.of("1", "2")) {
            assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(Long.parseLong(seq)).toString(),
                "Initialized", "true", seq, "seq-a", null)).status());
        }
        send(change("4", "false", null));
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, change("3", "true", null));
        assertEquals(0, count("tb_event"));
        assertEquals(0, published.size());
        var off = send(cell("other", START.toString(), "Initialized", "0", "1", "seq-a", null));
        assertEquals(Status.ACCEPTED, off.status());
        var explicit = send(cell("other", START.plusSeconds(1).toString(), "Changed", "true", "2", "seq-a", null));
        assertEquals("ACTIVE", explicit.eventStatus());
        assertEquals(1, count("tb_event"));
    }

    @Test
    void unknownAAndActiveBUseSeparateWatermarksAndOldGenerationCannotEndEither() {
        start();
        var a = send(change("10", "1", "A"));
        var beforeGap = permit;
        stop();
        start();
        assertEquals("UNKNOWN", events.findEventById(a.eventId()).orElseThrow().status());
        assertEquals(Status.ACCEPTED, send(cell("gate", START.plusSeconds(12).toString(),
            "Initialized", "false", "99", "seq-b", null)).status());
        var b = send(cell("gate", START.plusSeconds(13).toString(), "Changed", "true", "100", "seq-b", "B"));
        assertEquals("ACTIVE", b.eventStatus());
        assertNotEquals(a.eventId(), b.eventId());
        var late = change("12", "false", "A");
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION,
            observations.receive(target, beforeGap, "camera", late, now.get(), () -> true).diagnosticCode());
        var saved = events.findSourceById(a.sourceId()).orElseThrow();
        rejected(DeviceEventDiagnosticCode.MULTIPLE_ACTIVE, change("11", "1", "A"));
        assertEquals(saved, events.findSourceById(a.sourceId()).orElseThrow());
        assertEquals(3, count("tb_event_signal"));
        var restored = send(late);
        assertEquals(a.eventId(), restored.eventId());
        assertEquals("ENDED", restored.eventStatus());
        assertEquals(3L, restored.eventRevision());
        assertEquals("ACTIVE", events.findEventById(b.eventId()).orElseThrow().status());
        var current = events.findSourceById(a.sourceId()).orElseThrow();
        assertEquals(1, current.baselineActive());
        assertEquals("100", current.lastSequence());
        assertEquals("seq-b", current.sequenceScope());
        assertEquals(4, published.size());
    }

    @Test
    void snapshotAloneCannotResumeWithoutUniqueCorrelationAndComparableSequence() {
        start();
        var withId = send(change("1", "true", "match"));
        var noId = send(cell("second", START.plusSeconds(1).toString(), "Changed", "1", "1", "seq-a", null));
        stop();
        start();
        for (String name : List.of("gate", "second")) {
            assertEquals(Status.ACCEPTED, send(cell(name, START.plusSeconds(2).toString(),
                "Initialized", "true", "2", "seq-a", null)).status());
        }
        assertEquals(2, count("tb_event WHERE status='UNKNOWN'"));
        assertEquals("ENDED", send(change("3", "false", "match")).eventStatus());
        assertEquals(Status.ACCEPTED, send(cell("second", START.plusSeconds(3).toString(),
            "Changed", "0", "3", "seq-a", null)).status());
        assertEquals("UNKNOWN", events.findEventById(noId.eventId()).orElseThrow().status());
        assertEquals("ENDED", events.findEventById(withId.eventId()).orElseThrow().status());
        assertEquals(2, count("tb_event"));
    }

    @Test
    void crossScopeDeletionCannotUseTimeToDisguiseAnInvalidSequence() {
        start();
        var original = send(change("3", "true", "A"));
        String later = START.plusSeconds(4).toString();
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, cell("gate", later, "Deleted", null, "invalid", "seq-b", null));
        rejected(DeviceEventDiagnosticCode.OVERSIZE, cell("gate", later, "Deleted", null, "4".repeat(65), "seq-b", null));
        assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
        assertEquals(1, count("tb_event_source_state WHERE continuity='LIVE' AND last_sequence='3' AND capture_epoch=1"));
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, published.size());
        var ordered = send(cell("gate", later, "Deleted", null, "4", "seq-b", null));
        assertEquals(original.eventId(), ordered.eventId());
        assertEquals("UNKNOWN", ordered.eventStatus());
    }

    @Test
    void deletedRequiresTheExactPropertyAndOrderAndNeverWritesASignal() {
        start();
        var event = send(change("3", "true", null));
        rejected(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY, cell("gate", null, "Deleted", "true", "4", "seq-a", null));
        rejected(DeviceEventDiagnosticCode.UNORDERED_INPUT, cell("gate", null, "Deleted", null, "2", "seq-a", null));
        assertEquals(1, count("tb_event WHERE status='ACTIVE'"));
        var deleted = cell("gate", null, "Deleted", null, "4", "seq-a", null);
        var result = send(deleted);
        assertEquals(Status.ACCEPTED, result.status(), result.reason());
        assertEquals(event.eventId(), result.eventId());
        assertEquals("UNKNOWN", result.eventStatus());
        assertEquals(2L, result.eventRevision());
        assertEquals(1, count("tb_event_signal"));
        permit = permit.afterDeletion();
        assertEquals(Status.DUPLICATE, send(deleted).status());
        assertEquals(2L, events.findSourceById(event.sourceId()).orElseThrow().captureEpoch());
        assertEquals(2, published.size());
    }

    @Test
    void aSecondNodeCannotUseTheCurrentHoldersToken() {
        start();
        var origin = permit;
        connect();
        configure(target);
        assertEquals(DeviceEventDiagnosticCode.STALE_SUBSCRIPTION,
            observations.receive(target, origin, "camera", change("1", "1", "A"), now.get(), () -> true).diagnosticCode());
        assertEquals(0, count("tb_event_signal"));
    }

    @Test
    void pinnedChannelRejectsUnknownOrAmbiguousTokenAndAnyRotatedChild() {
        var child = registry.syncChannelRegistration("ONVIF", device.deviceId(), "ch-1", "physical-one");
        var mapping = new Channel("Rule", "gate", child.channelId(), child.channelRegistrationId(), child.authVersion());
        configure(new Target("one", device.registrationId(), device.authVersion(), rule("on1-seq"), null, List.of(mapping)));
        start();
        var first = send(change("1", "1", "A"));
        assertEquals(Status.ACCEPTED, first.status(), first.reason());
        assertEquals(child.channelRegistrationId(), events.findSourceById(first.sourceId()).orElseThrow().channelRegistrationId());
        rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, cell("other", START.toString(), "Changed", "0", "2", "seq-a", "A"));
        rejected(DeviceEventDiagnosticCode.SOURCE_DRIFT, new Notice(TOPICS_NAMESPACE, CELL, "Changed", START.toString(),
            List.of(pair("Rule", "gate"), pair("Rule", "other")), List.of(), change("2", "0", "A").data()));
        registry.syncChannelRegistration("ONVIF", device.deviceId(), "ch-1", "physical-two");
        assertTrue(gate.approved(target).isEmpty());
        assertEquals(Status.REJECTED, send(change("2", "0", "A")).status());
        assertEquals("ACTIVE", events.findEventById(first.eventId()).orElseThrow().status());
    }
}
