package io.github.lunasaw.voglander.web.api.onvif;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitterTestCapture;

import io.github.lunasaw.onvif.client.OnvifClient.DeviceInfo;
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
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.Effect;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.PrincipalType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;
import io.github.lunasaw.voglander.manager.event.OnvifSubscriptionManager;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventSubscriptionLeaseStore;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.TopicPolicy;
import io.github.lunasaw.voglander.service.event.OnvifCollectionScheduler;
import io.github.lunasaw.voglander.service.event.OnvifObservationService;
import io.github.lunasaw.voglander.service.event.OnvifSystemCollector;
import io.github.lunasaw.voglander.service.event.OnvifSystemCollector.Phase;
import io.github.lunasaw.voglander.service.event.OnvifV1IngestionGate;
import io.github.lunasaw.voglander.service.sse.DeviceEventSseBridge;
import io.github.lunasaw.voglander.service.sse.LocalSseEventBus;
import io.github.lunasaw.voglander.service.sse.SseDeliveryAuthorizer;
import io.github.lunasaw.voglander.service.sse.SseSubscriptionContext;

/** Real SDK transport against a loopback SOAP fixture. Only the provider address is relocated. */
class OnvifPullPointAdapterTest extends OnvifReadFixture {
    private static final String DEVICE_NS = "http://www.onvif.org/ver10/device/wsdl";
    private static final String EVENT_NS = "http://www.onvif.org/ver10/events/wsdl";
    private static final Pattern ACTION = Pattern.compile("/([A-Za-z]+?)(?:Request)?\"$");
    private final OnvifRegistry cameras = mock(OnvifRegistry.class);
    private final OnvifCredentialBook credentials = mock(OnvifCredentialBook.class);
    private final OnvifPresence presence = mock(OnvifPresence.class);
    private final OnvifNetwork network = new OnvifNetwork("127.0.0.1/32");
    private final AtomicLong nanos = new AtomicLong();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<String> failures = new CopyOnWriteArrayList<>();
    private OnvifRegistry.Camera camera;
    private OnvifCredentialBook.Trust trust;
    private OnvifSoap.Credentials auth;
    private OnvifPullPointAdapter adapter;
    private HttpServer server;
    private String origin;
    private volatile String serial = "fixture-one";
    private volatile String subscription;
    private volatile String eventEndpoint;
    private volatile String pullOverride;
    private volatile String activeDocument = "pull.xml";
    private volatile String properties = "properties.xml";
    private volatile boolean temporary;
    private volatile boolean filterSeen;

    @BeforeEach
    void serve() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        eventEndpoint = origin + "/events";
        subscription = origin + "/events/subscriptions/v1";
        server.createContext("/", this::respond);
        server.start();
        camera = new OnvifRegistry.Camera("one", "front", "local", origin + "/device");
        auth = new OnvifSoap.Credentials("operator", "fixture-pass");
        trust = new OnvifCredentialBook.Trust(camera.id(), camera.node(), camera.address(), "fixture", serial);
        when(cameras.get("one")).thenReturn(camera);
        when(credentials.available()).thenReturn(true);
        when(credentials.trust(camera)).thenReturn(trust);
        when(credentials.match(trust, URI.create(camera.address()))).thenReturn(Optional.of(
            new OnvifCredentialBook.RuleView("rule", "local", "local", "127.0.0.1/32", "fixture")));
        when(credentials.credentials("rule", "local", URI.create(camera.address()), "fixture")).thenReturn(auth);
        device = registry.syncDeviceRegistration("ONVIF", device.deviceId(),
            EventRegistrationIdentityManager.fingerprint("ONVIF", camera.node(), camera.address()), java.time.ZoneOffset.UTC);
        configure(target(new TopicPolicy("on1-seq", List.of("Rule", "VideoSourceConfigurationToken"), List.of("Rule"),
            List.of("counter-1"), "notices-1", "movements-1", true, false),
            new TopicPolicy("on1-time", List.of("VideoSourceToken"), List.of(), List.of(), null, null, false, false)));
        adapter = new OnvifPullPointAdapter(cameras, network, new OnvifSoap(network), credentials, presence, registry);
    }

    private OnvifSystemCollector.Loop loop() {
        return new OnvifSystemCollector(gate, ownership, observations, codec, diagnostics, adapter, now::get, nanos::get)
            .loop(target, () -> true);
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
        assertTrue(failures.isEmpty(), failures.toString());
    }

    private AnnotationConfigApplicationContext application(String yaml) {
        var context = new AnnotationConfigApplicationContext();
        var properties = new YamlPropertiesFactoryBean();
        properties.setResources(new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)));
        context.getEnvironment().getPropertySources().addFirst(new PropertiesPropertySource("isolated", properties.getObject()));
        var factory = context.getBeanFactory();
        factory.registerSingleton("jdbcTemplate", db);
        factory.registerSingleton("cameras", cameras);
        factory.registerSingleton("credentials", credentials);
        factory.registerSingleton("presence", presence);
        factory.registerSingleton("network", network);
        factory.registerSingleton("soap", new OnvifSoap(network));
        context.register(EventPlatformProperties.class, EventRegistrationIdentityStore.class,
            EventSubscriptionLeaseStore.class, EventRegistrationIdentityManager.class,
            OnvifSubscriptionManager.class, DeviceEventCanonicalCodec.class, DeviceEventStore.class,
            DeviceEventClockValidator.class, DeviceEventDiagnostics.class, DeviceEventManager.class,
            DeviceEventStateMachine.class, OnvifV1IngestionGate.class, OnvifObservationService.class,
            OnvifPullPointAdapter.class, OnvifSystemCollector.class, OnvifCollectionScheduler.class);
        context.refresh();
        return context;
    }

    @Test
    void realSpringWiringWithoutAnExplicitApprovalRemainsOff() {
        try (var context = application("voglander: { site-id: site }")) {
            var properties = context.getBean(OnvifCollectionProperties.class);
            assertFalse(properties.enabled());
            assertEquals(2, properties.workers());
            assertTrue(properties.devices().isEmpty());
            context.getBean(OnvifCollectionScheduler.class).dispatch();
        }
        assertEquals(0, count("tb_event_subscription_lease"));
        assertEquals(List.of(), calls);
    }

    @Test
    void boundSpringWorkerClaimsCreatesSynchronizesAndDrainsOnContextClose() {
        String approved = """
            voglander:
              site-id: site
              event:
                onvif:
                  enabled: true
                  site-id: site
                  workers: 1
                  devices:
                    - camera-id: one
                      registration-id: '%s'
                      auth-version: %d
                      cell-motion:
                        strategy: on1-seq
                        source-names: [Rule, VideoSourceConfigurationToken]
                        key-names: [Rule]
                        sequence-scopes: [counter-1]
                        notification-scope: notices-1
                        correlation-scope: movements-1
                        reset-safe: true
                      motion-alarm:
                        strategy: on1-time
                        source-names: [VideoSourceToken]
            """.formatted(device.registrationId(), device.authVersion());
        try (var context = application(approved)) {
            var properties = context.getBean(OnvifCollectionProperties.class);
            assertEquals(List.of(target), properties.devices());
            assertTrue(context.getBean(OnvifV1IngestionGate.class).isFormalOnvifV1Enabled());
            context.getBean(OnvifCollectionScheduler.class).dispatch();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='ACTIVE' AND topic_mask=3")));
        }
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        assertEquals(List.of("GetDeviceInformation", "GetServices", "GetEventProperties", "CreatePullPointSubscription",
            "SetSynchronizationPoint", "Unsubscribe"), calls);
    }

    @Test
    void realLosslessClientThroughDatabaseAndIndependentTemporarySession() {
        var temp = new OnvifEventService(network);
        temporary = true;
        assertEquals("ACTIVE", temp.subscribeRegistered(camera, "owner", auth).status());
        assertEquals(2, temp.pull(camera, "owner", auth).notices().size());
        assertEquals("CLOSED", temp.unsubscribe(camera, "owner", auth).status());
        for (String name : List.of("tb_event", "tb_event_source_state", "tb_event_signal", "tb_event_subscription_lease")) {
            assertEquals(0, count(name));
        }
        calls.clear();
        temporary = false;
        try (var task = loop()) {
            task.cycle();
            assertEquals(Phase.ACTIVE, task.health().phase(), diagnostics.recentRecords().toString());
            assertTrue(filterSeen);
            task.cycle();
            assertEquals(2, task.health().accepted(), diagnostics.recentRecords().toString());
            assertEquals(2, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(1, count("tb_event_source_state WHERE dedup_strategy='on1-time'"));
            assertEquals(1, count("tb_event_source_state WHERE dedup_strategy='on1-seq' AND last_sequence='21'"));
            assertEquals(1, count("tb_event_signal WHERE occurred_at='2026-12-26T00:00:01.000000007Z'"));
            assertEquals(1, count("tb_event_signal WHERE attributes_text LIKE '%zone-a%' AND attributes_text LIKE '%zone-b%'"));
            assertEquals(0, count("tb_event_source_state WHERE source_identity LIKE '%zone-%'"));
            task.cycle();
            assertEquals(2, task.health().duplicates());
            assertEquals(2, published.size());
            activeDocument = "pull-empty.xml";
            nanos.set(Duration.ofSeconds(39).toNanos());
            now.set(START.plusSeconds(39));
            task.cycle();
            assertEquals(2, count("tb_event_signal"));
            assertEquals(2, count("tb_event_source_state WHERE continuity='LIVE'"));
            assertTrue(calls.contains("Renew"));
        }
        assertEquals(List.of("GetDeviceInformation", "GetServices", "GetEventProperties", "CreatePullPointSubscription",
            "SetSynchronizationPoint", "PullMessages", "PullMessages", "Renew", "PullMessages", "Unsubscribe"), calls);
        assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        assertEquals(4, published.size());
        assertFalse(diagnostics.recentRecords().toString().contains(auth.password()));
    }

    @Test
    void aMatchingTrustRecordCannotOverrideAnOlderRegistrationEndpoint() {
        device = registry.syncDeviceRegistration("ONVIF", device.deviceId(),
            EventRegistrationIdentityManager.fingerprint("ONVIF", "previous-node", camera.address()), java.time.ZoneOffset.UTC);
        configure(target(target.cellMotion(), target.motionAlarm()));
        try (var task = loop()) {
            task.cycle();
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertTrue(calls.isEmpty());
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        }
    }

    @Test
    void confirmedIdentityChangeDuringObservationFencesTheActiveSessionEvenAfterAnOnlineProbe() {
        var probe = mock(OnvifSoap.class);
        var different = new DeviceInfo("fixture", "model", "v1", "changed", "fixture");
        var current = new DeviceInfo("fixture", "model", "v1", serial, "fixture");
        when(probe.identity(any(), any())).thenReturn(different, current);
        var health = new OnvifPresence(cameras, network, credentials, probe, false);
        adapter = new OnvifPullPointAdapter(cameras, network, new OnvifSoap(network), credentials, health, registry);
        try (var task = loop()) {
            task.cycle();
            task.cycle();
            assertEquals(2, count("tb_event WHERE status='ACTIVE'"));
            assertEquals("identity-changed", health.probe(camera.id(), auth).getData().state());
            assertEquals("online", health.probe(camera.id(), auth).getData().state());
            task.cycle();
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND ended_at IS NULL"));
            assertEquals(1, calls.stream().filter("PullMessages"::equals).count());
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void lateProbeFromPreviousSubscriptionCannotInterruptFreshObservation(boolean identityChanged, boolean scheduled)
        throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var probe = mock(OnvifSoap.class);
        when(cameras.list()).thenReturn(List.of(camera));
        var health = new OnvifPresence(cameras, network, credentials, probe, scheduled);
        adapter = new OnvifPullPointAdapter(cameras, network, new OnvifSoap(network), credentials, health, registry);
        var worker = Executors.newSingleThreadExecutor();
        try {
            Future<OnvifPresence.Status> delayed;
            try (var old = loop()) {
                pullOverride = frozen("pull.xml").replace("notice-21", "notice-20").replace("movement-8", "movement-7")
                    .replace("000021", "000020").replace("00:00:01.", "00:00:00.").replace("08:00:01+", "08:00:00+");
                old.cycle();
                old.cycle();
                assertEquals(Phase.ACTIVE, old.health().phase());
                assertEquals(2, count("tb_event WHERE status='ACTIVE' AND revision=1"));
                when(probe.identity(any(), any())).thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT))
                    .thenAnswer(invocation -> {
                        started.countDown();
                        assertTrue(resume.await(10, TimeUnit.SECONDS));
                        if (identityChanged) return new DeviceInfo("fixture", "model", "v1", "changed", "fixture");
                        throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
                    }).thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT));
                assertEquals("unreachable", health.probe(camera.id(), auth).getData().state());
                delayed = worker.submit(() -> {
                    if (!scheduled) return health.probe(camera.id(), auth).getData();
                    health.monitor();
                    return health.get(camera.id()).getData();
                });
                assertTrue(started.await(10, TimeUnit.SECONDS));
            }
            try (var fresh = loop()) {
                pullOverride = null;
                fresh.cycle();
                fresh.cycle();
                assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
                assertEquals(2, count("tb_event WHERE status='ACTIVE' AND revision=1"));
                var before = db.queryForList("SELECT * FROM tb_event ORDER BY event_id");
                resume.countDown();
                assertEquals(identityChanged ? "identity-changed" : "offline", delayed.get(10, TimeUnit.SECONDS).state());
                activeDocument = "pull-empty.xml";
                fresh.cycle();
                assertEquals(Phase.ACTIVE, fresh.health().phase());
                assertEquals(before, db.queryForList("SELECT * FROM tb_event ORDER BY event_id"));
                assertEquals(1, count("tb_event_subscription_lease WHERE subscription_epoch=2 AND lease_state='ACTIVE'"));
                // A fresh session needs its own two failed probes, regardless of the HTTP status history.
                health.probe(camera.id(), auth);
                fresh.cycle();
                assertEquals(Phase.ACTIVE, fresh.health().phase());
                assertEquals(before, db.queryForList("SELECT * FROM tb_event ORDER BY event_id"));
                assertEquals(2, count("tb_event_source_state WHERE continuity='LIVE' AND capture_epoch=2"));
                assertEquals(6, published.size());
                health.probe(camera.id(), auth);
                fresh.cycle();
                assertEquals(Phase.BACKOFF, fresh.health().phase());
                assertEquals(4, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
                assertEquals(2, count("tb_event_source_state WHERE gap_reason='OFFLINE' AND capture_epoch=3"));
                assertEquals(4, count("tb_event_signal"));
                assertEquals(8, published.size());
            }
        } finally {
            resume.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @CsvSource({"offline, false, 1", "identity-changed, true, 1", "identity-changed, false, 2",
        "offline, true, 2", "online, false, 1"})
    void lateProbeBeforePropertyDeletionCannotInterruptTheResynchronizedPullPoint(
            String delayedState, boolean scheduled, int deletions) throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var probe = mock(OnvifSoap.class);
        when(cameras.list()).thenReturn(List.of(camera));
        var health = new OnvifPresence(cameras, network, credentials, probe, scheduled);
        adapter = new OnvifPullPointAdapter(cameras, network, new OnvifSoap(network), credentials, health, registry);
        var timeout = new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
        when(probe.identity(any(), any())).thenThrow(timeout).thenAnswer(invocation -> {
            started.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            if ("offline".equals(delayedState)) throw timeout;
            return new DeviceInfo("fixture", "model", "v1", "online".equals(delayedState) ? serial : "changed", "fixture");
        }).thenThrow(timeout);
        String pull = frozen("pull.xml");
        String tag = "<wsnt:NotificationMessage>";
        String active = pull.substring(0, pull.indexOf(tag)) + pull.substring(pull.lastIndexOf(tag));
        String deleted = active.replace("Changed", "Deleted").replace("<tt:SimpleItem Name=\"State\" Value=\"1\"/>", "");
        var worker = Executors.newSingleThreadExecutor();
        try (var task = loop()) {
            pullOverride = active;
            task.cycle();
            task.cycle();
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals("unreachable", health.probe(camera.id(), auth).getData().state());
            var delayed = worker.submit(() -> {
                if (!scheduled) return health.probe(camera.id(), auth).getData();
                health.monitor();
                return health.get(camera.id()).getData();
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            for (int i = 1; i <= deletions; i++) {
                pullOverride = deleted.replace("08:00:01+", "08:00:0" + (i * 2) + "+");
                task.cycle();
                assertEquals(i, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
                assertEquals(1, count("tb_event_source_state WHERE continuity='GAP' AND gap_reason='DELETED'"));
                pullOverride = active.replace("08:00:01+", "08:00:0" + (i * 2 + 1) + "+");
                task.cycle();
                assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            }
            assertEquals(1, calls.stream().filter("CreatePullPointSubscription"::equals).count());
            assertEquals(deletions + 1, calls.stream().filter("SetSynchronizationPoint"::equals).count());
            String source = db.queryForObject("SELECT source_id FROM tb_event_source_state", String.class);
            var before = propertyRows(source);
            // An older successful probe must not erase this generation's first failure either.
            boolean lateSuccess = "online".equals(delayedState);
            if (lateSuccess) health.probe(camera.id(), auth);
            resume.countDown();
            assertEquals(delayedState, delayed.get(10, TimeUnit.SECONDS).state());
            pullOverride = null;
            activeDocument = "pull-empty.xml";
            task.cycle();
            assertAll(() -> assertEquals(Phase.ACTIVE, task.health().phase()),
                () -> assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=1")),
                () -> assertEquals(deletions, count("tb_event WHERE status='UNKNOWN' AND revision=2")),
                () -> assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='ACTIVE'")));
            assertEquals(before, propertyRows(source));
            if (!lateSuccess) health.probe(camera.id(), auth);
            task.cycle();
            assertEquals(Phase.ACTIVE, task.health().phase());
            assertEquals(before, propertyRows(source));
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='ACTIVE' AND subscription_epoch=" + (deletions + 1)));
            assertEquals(2 * deletions + 1, published.size());
            health.probe(camera.id(), auth);
            task.cycle();
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertEquals(deletions + 1, count("tb_event WHERE status='UNKNOWN' AND revision=2 AND ended_at IS NULL"));
            assertEquals(1, count("tb_event_source_state WHERE gap_reason='OFFLINE' AND capture_epoch=" + (deletions + 2)));
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
            assertEquals(deletions + 1, count("tb_event_signal"));
            assertEquals(2 * deletions + 2, published.size());
        } finally {
            resume.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void synchronizationPreservesConfirmedInterruptionsAndInitialProbeHistory(boolean identityChanged) throws Exception {
        var probe = mock(OnvifSoap.class);
        var timeout = new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
        if (identityChanged) {
            when(probe.identity(any(), any())).thenReturn(new DeviceInfo("fixture", "model", "v1", "changed", "fixture"));
        } else {
            when(probe.identity(any(), any())).thenThrow(timeout);
        }
        var health = new OnvifPresence(cameras, network, credentials, probe, false);
        adapter = new OnvifPullPointAdapter(cameras, network, new OnvifSoap(network), credentials, health, registry);
        try (var session = adapter.open(target)) {
            session.capabilities();
            session.subscribe(Duration.ofSeconds(60));
            health.probe(camera.id(), auth);
            session.synchronize();
            if (!identityChanged) {
                assertNull(session.interruption());
                health.probe(camera.id(), auth);
            }
            var reason = identityChanged ? DeviceEventGapReasonEnum.OBSERVATION_GAP : DeviceEventGapReasonEnum.OFFLINE;
            assertEquals(reason, session.interruption());
            session.synchronize();
            assertEquals(reason, session.interruption());
        }
    }

    @Test
    void resynchronizationResetsOnlyItsOwnUnconfirmedFailures() throws Exception {
        var probe = mock(OnvifSoap.class);
        when(probe.identity(any(), any())).thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT));
        var health = new OnvifPresence(cameras, network, credentials, probe, false);
        adapter = new OnvifPullPointAdapter(cameras, network, new OnvifSoap(network), credentials, health, registry);
        try (var first = adapter.open(target)) {
            first.capabilities();
            first.subscribe(Duration.ofSeconds(60));
            first.synchronize();
            health.probe(camera.id(), auth);
            first.synchronize();
            assertEquals("offline", health.probe(camera.id(), auth).getData().state());
            assertNull(first.interruption());
            try (var other = adapter.open(target)) {
                health.probe(camera.id(), auth);
                first.synchronize();
                health.probe(camera.id(), auth);
                assertNull(first.interruption());
                assertEquals(DeviceEventGapReasonEnum.OFFLINE, other.interruption());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void renameDuringSubscriptionOnlyChangesTheNameOfNewEvents(boolean duringPull) throws IOException {
        try (var task = loop()) {
            task.cycle();
            task.cycle();
            assertEquals(2, count("tb_event WHERE device_name='front' AND status='ACTIVE'"));
            var renamed = new OnvifRegistry.Camera(camera.id(), "back", camera.node(), camera.address());
            // In the second case the name changes after the server receives the activation request.
            when(cameras.get(camera.id())).thenAnswer(invocation ->
                !duringPull || calls.stream().filter("PullMessages"::equals).count() >= 3 ? renamed : camera);
            when(credentials.trust(renamed)).thenReturn(trust);
            String pull = frozen("pull.xml");
            pullOverride = pull.replace("08:00:01+08:00", "08:00:02+08:00")
                .replace("Name=\"State\" Value=\"1\"", "Name=\"State\" Value=\"0\"");
            task.cycle();
            assertEquals(1, count("tb_event WHERE device_name='front' AND status='ENDED' AND revision=2"));
            pullOverride = pull.replace("08:00:01+08:00", "08:00:03+08:00");
            task.cycle();
            assertEquals(Phase.ACTIVE, task.health().phase());
            assertEquals(1, count("tb_event WHERE device_name='back' AND status='ACTIVE' AND revision=1"));
            assertEquals(2, count("tb_event WHERE device_name='front'"));
            assertEquals(2, count("tb_event_source_state WHERE capture_epoch=1 AND continuity='LIVE'"));
            assertEquals(1, count("tb_event_subscription_lease WHERE subscription_epoch=1 AND lease_state='ACTIVE'"));
            assertEquals(1, calls.stream().filter("CreatePullPointSubscription"::equals).count());
            assertEquals(4, published.size());
        }
    }

    @Test
    void aCachedOfflineVerdictEndsOneGenerationButCannotPreventFreshIdentityChecksForever() throws Exception {
        var probe = mock(OnvifSoap.class);
        var failure = new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.GATEWAY_TIMEOUT);
        when(probe.identity(any(), any())).thenThrow(failure);
        var health = new OnvifPresence(cameras, network, credentials, probe, false);
        adapter = new OnvifPullPointAdapter(cameras, network, new OnvifSoap(network), credentials, health, registry);
        try (var task = loop()) {
            task.cycle();
            task.cycle();
            assertEquals(2, count("tb_event WHERE status='ACTIVE'"));
            assertEquals("unreachable", health.probe(camera.id(), auth).getData().state());
            assertEquals("offline", health.probe(camera.id(), auth).getData().state());
            task.cycle();
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertEquals(2, count("tb_event WHERE status='UNKNOWN' AND ended_at IS NULL"));
            assertEquals(2, count("tb_event_source_state WHERE gap_reason='OFFLINE'"));
            task.cycle();
            assertEquals(Phase.ACTIVE, task.health().phase());
            activeDocument = "pull-empty.xml";
            task.cycle();
            assertEquals(Phase.ACTIVE, task.health().phase());
            assertEquals(2, calls.stream().filter("GetDeviceInformation"::equals).count());
            assertEquals(2, calls.stream().filter("PullMessages"::equals).count());
            assertEquals(2, count("tb_event_signal"));
        }
    }

    @Test
    void unavailableCredentialUntrustedIdentityAndForeignAddressesNeverReachPull() {
        when(credentials.available()).thenReturn(false);
        try (var task = loop()) {
            task.cycle();
            assertTrue(calls.isEmpty());
            when(credentials.available()).thenReturn(true);
            serial = "other-camera";
            task.cycle();
            assertEquals(List.of("GetDeviceInformation"), calls);
            serial = trust.serial();
            calls.clear();
            eventEndpoint = "http://127.0.0.1:1/events";
            task.cycle();
            assertEquals(List.of("GetDeviceInformation", "GetServices"), calls);
            eventEndpoint = origin + "/events";
            subscription = "http://127.0.0.1:1/unrelated";
            calls.clear();
            task.cycle();
            assertEquals(List.of("GetDeviceInformation", "GetServices", "GetEventProperties", "CreatePullPointSubscription"), calls);
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
        }
        assertEquals(0, count("tb_event_signal"));
    }

    @Test
    void unboundAliasAndShadowedNamespaceRequireSameSubscriptionCapability() {
        configure(target(null, new TopicPolicy("on1-time", List.of(), List.of(), List.of(), null, null, false, true)));
        activeDocument = "pull-boundaries.xml";
        try (var task = loop()) {
            task.cycle();
            task.cycle();
            assertEquals(1, count("tb_event_source_state WHERE baseline_active=0 AND continuity='LIVE'"));
            assertEquals(1, count("tb_event_signal WHERE outcome='BASELINE'"));
            assertEquals(0, count("tb_event"));
            assertEquals(6, task.health().rejected());
            assertTrue(diagnostics.count(DeviceEventDiagnosticCode.UNKNOWN_NAMESPACE) >= 2);
            assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.MULTI_VALUE_PROPERTY));
            assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.INVALID_PROPERTY_OPERATION));
            assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.INVALID_BOOLEAN));
        }
        properties = "properties-shadow.xml";
        try (var task = loop()) {
            task.cycle();
            task.cycle();
            assertEquals(0, task.health().accepted());
            assertEquals(0, task.health().duplicates());
        }
        assertEquals(1, count("tb_event_signal"));
    }

    private SseEmitterTestCapture subscribe(LocalSseEventBus bus) {
        var capture = new SseEmitterTestCapture();
        capture.attach(bus.register(SseSubscriptionContext.authorized("107", Set.of("event.created", "event.updated"),
            SESSION, Instant.now().plusSeconds(300))));
        return capture;
    }

    @Test
    void realPullToCommittedFramesAndHttpRecoversAcrossAMissedRevisionAndRevocation() throws Exception {
        web();
        var grant = acl.grant(PrincipalType.USER, 107L, device.siteId(), ScopeType.DEVICE,
            device.registrationId(), null, Effect.ALLOW);
        var bus = new LocalSseEventBus(new SseDeliveryAuthorizer(acl, writer, Clock.systemUTC()));
        var bridge = new DeviceEventSseBridge(bus);
        var producer = new DeviceEventManager(events, registry, new DeviceEventStateMachine(codec), codec,
            time, diagnostics, item -> {
                var event = (DeviceEventCommittedAppEvent) item;
                published.add(event);
                bridge.onCommitted(event);
            }, local, 3, 1L, delay -> {});
        ownership = new OnvifSubscriptionManager(events, new EventSubscriptionLeaseStore(db, now::get), registry, producer);
        observations = new OnvifObservationService(gate, ownership, producer, codec, time, diagnostics);
        var first = subscribe(bus);
        String pull = frozen("pull.xml");
        // Keep only the VideoSource/MotionAlarm property in this single-source lifecycle.
        String tag = "<wsnt:NotificationMessage>";
        int begin = pull.indexOf(tag);
        int second = pull.indexOf(tag, begin + 1);
        assertTrue(begin > 0 && second > begin);
        String original = pull.substring(0, begin) + pull.substring(second);
        pullOverride = original;
        try (var task = loop()) {
            task.cycle();
            task.cycle();
            assertEquals(1, published.size());
            var id = published.get(0).eventId();
            assertTrue(first.dump().contains("event:event.created"));
            assertTrue(first.dump().contains("id:" + id + ":1"));
            assertSameRevision(id, "1", "ACTIVE", null);
            var firstWire = first.dump();
            task.cycle();
            assertEquals(1, task.health().duplicates());
            assertEquals(firstWire, first.dump());
            first.triggerCompletion();
            assertEquals(0, bus.emitterCount());
            pullOverride = original.replace("08:00:01+08:00", "08:00:02+08:00");
            task.cycle();
            assertEquals(2, events.findEventById(id).orElseThrow().revision());
            assertEquals(firstWire, first.dump());
            var reconnected = subscribe(bus);
            assertEquals("", reconnected.dump());
            pullOverride = original.replace("08:00:01+08:00", "08:00:03+08:00")
                .replace("Name=\"State\" Value=\"1\"", "Name=\"State\" Value=\"0\"");
            task.cycle();
            assertTrue(reconnected.dump().contains("event:event.updated"));
            assertTrue(reconnected.dump().contains("id:" + id + ":3"));
            assertFalse(reconnected.dump().contains(id + ":2"));
            assertFalse(reconnected.dump().contains(device.registrationId()));
            assertEquals(List.of(1L, 2L, 3L), published.stream().map(DeviceEventCommittedAppEvent::revision).toList());
            assertSameRevision(id, "3", "ENDED", 2000L);
            assertTrue(acl.revoke(grant));
            String retained = reconnected.dump();
            pullOverride = original.replace("08:00:01+08:00", "08:00:04+08:00");
            task.cycle();
            assertEquals(4, published.size());
            var newId = published.get(3).eventId();
            assertNotEquals(id, newId);
            assertEquals(4, count("tb_event_signal"));
            assertEquals(retained, reconnected.dump());
            read(null, 403);
            read(id, 404);
            read(newId, 404);
            assertEquals(0, bridge.publicationFailureCount());
        }
    }

    @Test
    void oversizedPropertyIsIsolatedFromItsValidSiblingAndDiagnosticsNeverContainInput() throws IOException {
        var logger = (Logger) LoggerFactory.getLogger(DeviceEventDiagnostics.class);
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        String marker = "sensitive-rule-canary";
        try (var task = loop()) {
            task.cycle();
            task.cycle();
            assertEquals(2, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            String source = db.queryForObject(
                "SELECT source_id FROM tb_event_source_state WHERE dedup_strategy='on1-seq'", String.class);
            var before = propertyRows(source);
            assertTrue(before.stream().allMatch(rows -> rows.size() == 1));
            String batch = frozen("pull.xml");
            String extra = "<tt:SimpleItem Name=\"Rule\" Value=\"" + marker + "\"/>";
            // The original CellMotion property has three Source entries. The adjacent video alarm is valid.
            pullOverride = batch.replaceFirst("</tt:Source>", extra.repeat(62) + "</tt:Source>")
                .replace("08:00:01+08:00", "08:00:02+08:00");
            task.cycle();
            assertEquals(Phase.ACTIVE, task.health().phase());
            assertEquals(1, task.health().rejected());
            assertEquals(3, task.health().accepted());
            assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.OVERSIZE));
            assertEquals(before, propertyRows(source));
            assertEquals(1, count("tb_event WHERE status='ACTIVE' AND revision=2"));
            assertEquals(3, count("tb_event_signal"));
            assertEquals(3, published.size());
            task.cycle();
            assertEquals(2, task.health().rejected());
            assertEquals(1, task.health().duplicates());
            assertEquals(2, diagnostics.count(DeviceEventDiagnosticCode.OVERSIZE));
            assertEquals(before, propertyRows(source));
            assertEquals(3, count("tb_event_signal"));
            assertEquals(3, published.size());
            var lines = captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertEquals(2, lines.stream().filter(line -> line.contains("OVERSIZE")).count());
            for (String value : List.of(marker, "fixture-pass", "notice-21")) {
                assertFalse(lines.toString().contains(value));
                assertFalse(diagnostics.recentRecords().toString().contains(value));
            }
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    private List<List<java.util.Map<String, Object>>> propertyRows(String source) {
        return List.of(
            db.queryForList("SELECT * FROM tb_event_source_state WHERE source_id=?", source),
            db.queryForList("SELECT * FROM tb_event WHERE source_id=? ORDER BY event_id", source),
            db.queryForList("SELECT * FROM tb_event_signal WHERE source_id=? ORDER BY signal_id", source));
    }

    @Test
    void overLimitBatchCannotChangeAnyLiveSource() throws IOException {
        String batch = frozen("pull.xml");
        String end = "</wsnt:NotificationMessage>";
        int first = batch.indexOf("<wsnt:NotificationMessage");
        int last = batch.indexOf(end) + end.length();
        assertTrue(first > 0 && last > first);
        assertOversizeRejected(batch.substring(0, first) + batch.substring(first, last).repeat(32) + batch.substring(last));
    }

    @Test
    void oversizedSoapBodyCannotChangeAnyLiveSource() throws IOException {
        assertOversizeRejected(frozen("pull.xml") + " ".repeat(262145));
    }

    private void assertOversizeRejected(String invalid) {
        try (var task = loop()) {
            task.cycle();
            task.cycle();
            assertEquals(2, count("tb_event WHERE status='ACTIVE'"));
            pullOverride = invalid;
            assertFalse(task.cycle().isZero());
            assertEquals(1, diagnostics.count(DeviceEventDiagnosticCode.OVERSIZE), diagnostics.recentRecords().toString());
            assertEquals(1, task.health().rejected());
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertEquals(2, count("tb_event WHERE status='ACTIVE' AND revision=1"));
            assertEquals(2, count("tb_event_source_state WHERE continuity='LIVE' AND capture_epoch=1"));
            assertEquals(2, count("tb_event_signal"));
            assertEquals(2, published.size());
            pullOverride = null;
            task.cycle();
            assertEquals(2, task.health().duplicates());
            assertEquals(Phase.ACTIVE, task.health().phase());
            assertEquals(1, calls.stream().filter("CreatePullPointSubscription"::equals).count());
        }
    }

    @Test
    void noSecondSoapActionMayUseACredentialWhoseTrustChanged() {
        try (var task = loop()) {
            task.cycle();
            assertEquals(Phase.ACTIVE, task.health().phase());
            when(credentials.trust(camera)).thenReturn(null);
            task.cycle();
            assertEquals(Phase.BACKOFF, task.health().phase());
            assertFalse(calls.contains("PullMessages"));
            assertFalse(calls.contains("Unsubscribe"));
            assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
            assertEquals(0, count("tb_event_signal"));
        }
    }

    private static String envelope(String action, String payload) {
        return "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:d=\"" + DEVICE_NS
            + "\"><s:Body><d:" + action + "Response>" + payload + "</d:" + action + "Response></s:Body></s:Envelope>";
    }

    private static String frozen(String filename) throws IOException {
        var document = new ClassPathResource("protocol/device-event/v1/onvif/" + filename);
        try (var stream = document.getInputStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            var action = ACTION.matcher(exchange.getRequestHeaders().getFirst("Content-Type"));
            if (!action.find()) {
                failures.add("unexpected action");
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            String command = action.group(1);
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!body.contains("UsernameToken") || body.contains(auth.password())) failures.add("unexpected authentication");
            calls.add(command);
            if ("CreatePullPointSubscription".equals(command) && !temporary) {
                filterSeen = body.contains("tns1:RuleEngine/CellMotionDetector/Motion") && body.contains("tns1:VideoSource/MotionAlarm");
            }
            String reply = switch (command) {
                case "GetDeviceInformation" -> envelope(command, "<d:Manufacturer>Fixture</d:Manufacturer>"
                    + "<d:SerialNumber>" + serial + "</d:SerialNumber><d:Model>one</d:Model>");
                case "GetServices" -> envelope(command, "<d:Service><d:Namespace>" + EVENT_NS
                    + "</d:Namespace><d:XAddr>" + eventEndpoint + "</d:XAddr></d:Service>");
                case "GetEventProperties" -> frozen(properties);
                case "CreatePullPointSubscription" -> frozen("subscribe.xml")
                    .replace("https://camera.invalid/events/subscriptions/v1", subscription);
                case "SetSynchronizationPoint" -> frozen("sync.xml");
                case "PullMessages" -> pullOverride == null ? frozen(activeDocument) : pullOverride;
                case "Renew" -> frozen("renew.xml");
                case "Unsubscribe" -> frozen("unsubscribe.xml");
                default -> throw new IOException("unexpected SOAP action");
            };
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/soap+xml");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
