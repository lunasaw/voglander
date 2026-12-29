package io.github.lunasaw.voglander.service.event;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult.Status;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.DeviceEventClockValidator;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.event.OnvifSubscriptionManager;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventSubscriptionLeaseStore;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.TopicPolicy;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Notice;

public abstract class OnvifCollectionFixture {
    protected static final String CELL = DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION;
    protected static final String VIDEO = DeviceEventCanonicalCodec.ONVIF_TOPIC_VIDEO_SOURCE_MOTION;
    protected static final String TOPICS_NAMESPACE = DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE;
    protected static final Instant START = Instant.parse("2026-12-26T00:00:00Z");
    protected final AtomicReference<Instant> now = new AtomicReference<>(START);
    protected final List<DeviceEventCommittedAppEvent> published = Collections.synchronizedList(new ArrayList<>());
    protected final DeviceEventDiagnostics diagnostics = new DeviceEventDiagnostics();
    protected final DeviceEventCanonicalCodec codec = new DeviceEventCanonicalCodec();
    protected final DeviceEventClockValidator time = new DeviceEventClockValidator();
    protected final Clock local = Clock.fixed(START, ZoneOffset.UTC);
    protected EventRegistrationIdentityManager registry;
    protected OnvifSubscriptionManager ownership;
    protected DeviceEventStore events;
    protected DeviceEventManager writer;
    protected OnvifObservationService observations;
    protected ResolvedEventSource device;
    protected Target target;
    protected SubscriptionPermit permit;
    protected OnvifV1IngestionGate gate;
    protected JdbcTemplate db;
    protected String url;

    @BeforeEach
    protected void init(@TempDir Path dir) {
        url = "jdbc:sqlite:" + dir.resolve("events.db") + "?foreign_keys=on&busy_timeout=10000";
        var source = new DriverManagerDataSource(url);
        SqliteSchemaInitializer schema = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(schema, "dataSource", source);
        schema.initSchemaIfEmpty();
        connect();
        // The schema migration grants the built-in administrator a SITE ACL for
        // every registration. These collection tests exercise the explicit
        // user-scoped lease and ACL paths, so remove that seeded row and disable
        // the trigger source before creating the fixture registration.
        db.update("DELETE FROM tb_event_resource_acl");
        db.update("UPDATE tb_role SET status = 0 WHERE role_name = ?", "系统管理员");
        device = registry.syncDeviceRegistration("ONVIF", "onvif-one", "endpoint", ZoneOffset.UTC);
        configure(target(rule("on1-seq"), null));
    }

    protected void connect() {
        db = new JdbcTemplate(new DriverManagerDataSource(url));
        events = new DeviceEventStore(db);
        var leases = new EventSubscriptionLeaseStore(db, now::get);
        registry = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(db),
            new EventPlatformProperties("site"), local, leases);
        writer = new DeviceEventManager(events, registry, new DeviceEventStateMachine(codec), codec, time, diagnostics,
            e -> { if (e instanceof DeviceEventCommittedAppEvent event) published.add(event); },
            local, 3, 1L, delay -> {});
        ownership = new OnvifSubscriptionManager(events, leases, registry, writer);
    }

    protected static TopicPolicy rule(String strategy) {
        return new TopicPolicy(strategy, List.of("Rule"), List.of(), List.of("seq-a", "seq-b"),
            "id1".equals(strategy) ? "device-notices" : null, "movements", true, false);
    }

    protected Target target(TopicPolicy cell, TopicPolicy video) {
        return new Target("one", device.registrationId(), device.authVersion(), cell, video, List.of());
    }

    protected void configure(Target configured) {
        target = configured;
        var settings = new OnvifCollectionProperties(true, "site", List.of(target), 2);
        gate = new OnvifV1IngestionGate(diagnostics, local, registry, settings);
        observations = new OnvifObservationService(gate, ownership, writer, codec, time, diagnostics);
    }

    protected void start() {
        var approved = gate.approved(target).orElseThrow();
        var held = ownership.claim(approved.device(), target.digest(codec), Duration.ofSeconds(60)).orElseThrow();
        var ready = ownership.advance(held, 32, true).orElseThrow();
        permit = ownership.activate(ready, target.topicMask(), Duration.ofSeconds(60)).orElseThrow();
    }

    protected void stop() {
        var isolated = ownership.interrupt(permit, DeviceEventGapReasonEnum.SUBSCRIPTION_LOST).orElseThrow();
        assertEquals(SubscriptionPermit.State.RELEASED, ownership.advance(isolated, 32, false).orElseThrow().state());
    }

    protected static NameValuePair pair(String key, String value) {
        return new NameValuePair(key, value);
    }

    protected static Notice cell(String name, String time, String op, String value, String count, String scope, String event) {
        List<NameValuePair> data = new ArrayList<>();
        if (value != null) data.add(pair("IsMotion", value));
        if (count != null) data.add(pair("Sequence", count));
        if (scope != null) data.add(pair("SequenceScope", scope));
        if (event != null) {
            data.add(pair("EventId", event));
            data.add(pair("CorrelationScope", "movements"));
        }
        return new Notice(TOPICS_NAMESPACE, CELL, op, time, List.of(pair("Rule", name)), List.of(), data);
    }

    protected static Notice change(String sequence, String value, String event) {
        return cell("gate", START.plusSeconds(Long.parseLong(sequence)).toString(), "Changed", value, sequence, "seq-a", event);
    }

    protected static Notice append(Notice n, NameValuePair... extra) {
        var data = new ArrayList<>(n.data());
        Collections.addAll(data, extra);
        return new Notice(n.namespaceUri(), n.path(), n.operation(), n.deviceTime(), n.sources(), n.keys(), data);
    }

    protected DeviceSignalIngestResult send(Notice n) {
        return send(permit, n);
    }

    protected DeviceSignalIngestResult send(SubscriptionPermit generation, Notice n) {
        return observations.receive(target, generation, "camera", n, now.get(), () -> true);
    }

    protected int count(String table) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    protected void rejected(DeviceEventDiagnosticCode code, Notice n) {
        var result = send(n);
        assertEquals(Status.REJECTED, result.status(), result.reason());
        assertEquals(code, result.diagnosticCode(), result.reason());
    }
}
