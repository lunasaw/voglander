package io.github.lunasaw.voglander.web.api.onvif;

import static io.github.lunasaw.voglander.web.api.onvif.OnvifAlarmInputs.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.mockito.MockedConstruction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.voglander.manager.assembler.AlarmAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifAlarmManager;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore.AlarmSource;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore.CascadeAssociation;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.common.event.AlarmCreatedEvent;
import io.github.lunasaw.voglander.manager.service.AlarmService;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore.RegistrationRow;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.sse.SseRelayListener;
import io.github.lunasaw.voglander.web.api.alarm.assembler.AlarmWebAssembler;
import io.github.lunasaw.voglander.web.api.alarm.controller.AlarmController;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

class OnvifAlarmContractTest {
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    private final ObjectMapper json = new ObjectMapper();
    private final AnnotationConfigApplicationContext beans = new AnnotationConfigApplicationContext();
    private final OnvifDeviceStore cameras = mock(OnvifDeviceStore.class);
    private final DeviceRegistrationStore assets = mock(DeviceRegistrationStore.class);
    private final AlarmService rows = mock(AlarmService.class);
    private final SseEventBus bus = mock(SseEventBus.class);
    private final ConcurrentLinkedQueue<List<EventClient.Notification>> batches = new ConcurrentLinkedQueue<>();
    private final OnvifAlarmStore data = new OnvifAlarmStore(rows);
    private AlarmSource source;
    private CascadeAssociation association;
    private JsonNode contract;
    private JsonNode sdk;
    private RegistrationRow registration;
    private MockMvc mvc;
    private boolean loopback;
    private boolean badLease;
    private boolean advanceClock;
    private DeviceHook duringPull = () -> {};
    private interface DeviceHook { void run() throws Exception; }

    @AfterEach
    void close() {
        beans.close();
    }

    private void start(String enabled) throws Exception {
        assertEquals(SHA, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(RAW.getBytes(StandardCharsets.UTF_8))));
        contract = json.readTree(RAW);
        sdk = contract.get("sdk");
        var camera = contract.get("camera");
        registration = new RegistrationRow(camera.get("id").asText(), camera.get("name").asText(),
            camera.get("node").asText(), loopback ? contract.get("loopback").asText() : camera.get("address").asText());
        when(cameras.get(registration.id())).thenAnswer(i -> registration);
        var asset = contract.get("registration");
        String id = asset.get("deviceId").asText();
        int type = asset.get("type").asInt();
        source = new AlarmSource(registration, id, type, asset.get("serverIp").asText(), asset.get("ip").asText(),
            asset.get("port").asInt());
        association = new CascadeAssociation(type, registration.id(), registration.id(), false, false);
        when(assets.cascadeAssociation(id, id)).thenAnswer(i -> association);
        when(cameras.lockAlarmSource(registration.id(), id)).thenAnswer(i -> {
            data.lock();
            return registration == null ? null : source;
        });
        doAnswer(i -> {
            var event = i.<SseEvent>getArgument(0);
            assertEquals(contract.at("/sse/topic").asText(), event.getTopic());
            assertEquals(contract.at("/sse/data"), json.valueToTree(event.getData()));
            assertFalse(data.committed.isEmpty());
            data.order.add("sse");
            return null;
        }).when(bus).publish(any());
        beans.addApplicationListener(e -> {
            if (e instanceof org.springframework.context.PayloadApplicationEvent<?> payload) {
                assertFalse(payload.getPayload() instanceof AlarmCreatedEvent);
            }
        });
        var auth = mock(AuthService.class);
        for (var it = contract.get("actors").fields(); it.hasNext();) {
            var actor = it.next();
            when(auth.getUserByToken(actor.getKey())).thenReturn(json.treeToValue(actor.getValue(), UserDTO.class));
        }
        var transport = mock(OnvifClient.class);
        when(transport.services(any(), isNull())).thenReturn(Map.of(EventClient.SERVICE, URI.create(loopback ? registration.endpoint() : sdk.get("service").asText())));
        var network = new OnvifNetwork(contract.get("network").asText());
        var clock = mock(Clock.class);
        long now = Instant.parse(sdk.get("currentTime").asText()).toEpochMilli();
        when(clock.millis()).thenAnswer(i -> advanceClock ? now + 121000 : now);
        if (enabled != null) {
            beans.getEnvironment().getPropertySources().addFirst(new MapPropertySource("contract",
                Map.of(contract.get("property").asText(), enabled)));
        }
        beans.registerBean(OnvifEventService.class, () -> new OnvifEventService(network, transport, clock));
        beans.registerBean(OnvifDeviceStore.class, () -> cameras);
        beans.registerBean(DeviceRegistrationStore.class, () -> assets);
        beans.getBeanFactory().registerSingleton("deviceManager", mock(DeviceManager.class));
        beans.registerBean(AlarmService.class, () -> rows);
        beans.registerBean(SseEventBus.class, () -> bus);
        beans.registerBean(OnvifAlarmStore.class, () -> data);
        beans.register(OnvifAlarmManager.class, OnvifAlarmNotifications.class);
        beans.register(Transactions.class, OnvifRegistry.class, OnvifEventController.class, OnvifDeviceManager.class,
            AlarmManager.class, AlarmAssembler.class, AlarmController.class, AlarmWebAssembler.class, SseRelayListener.class);
        beans.refresh();
        mvc = MockMvcBuilders.standaloneSetup(beans.getBean(OnvifEventController.class), beans.getBean(AlarmController.class))
            .addInterceptors(new JwtAuthInterceptor(auth)).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private MockedConstruction<EventClient> device() {
        return mockConstruction(EventClient.class, (client, context) -> {
            when(client.subscribe(any(), isNull())).thenReturn(new EventClient.Subscription(URI.create(loopback ? registration.endpoint() : sdk.get("endpoint").asText()),
                sdk.get("currentTime").asText(), sdk.get("terminationTime").asText()));
            when(client.pull(any(), any(), anyInt(), isNull())).thenAnswer(i -> {
                duringPull.run();
                return new EventClient.PullResult(sdk.get("currentTime").asText(),
                    (badLease ? sdk.get("currentTime") : sdk.get("terminationTime")).asText(), batches.remove());
            });
        });
    }

    private void subscribe(String step) throws Exception {
        try (var device = device()) {
            call(step);
            assertEquals(1, device.constructed().size());
        }
    }

    private void batch(String... samples) throws Exception {
        var entries = new ArrayList<EventClient.Notification>();
        for (String sample : samples) {
            entries.add(json.treeToValue(contract.get("samples").get(sample), EventClient.Notification.class));
        }
        batches.add(entries);
    }

    private void call(String step) throws Exception {
        JsonNode api = contract.get("http").get(step);
        String path = api.get("path").asText();
        var req = request(HttpMethod.valueOf(api.get("method").asText()), path).servletPath(path);
        api.get("headers").fields().forEachRemaining(e -> req.header(e.getKey(), e.getValue().asText()));
        if (api.has("body")) req.content(json.writeValueAsBytes(api.get("body")));
        var result = mvc.perform(req).andReturn().getResponse();
        assertEquals(api.get("status").asInt(), result.getStatus(), step);
        assertEquals(api.get("response"), json.readTree(result.getContentAsByteArray()), step);
    }

    @Test
    void authorizedPullCommitsAndReadsThroughExistingAlarmRoutes() throws Exception {
        start("true");
        subscribe("subscribe");
        batch("hit");
        call("pull");
        call("state");
        verify(rows).save(any());
        call("page");
        call("detail");
        assertEquals(List.of("save", "commit", "sse"), data.order);
        batch("next");
        call("subsequent");
        call("secondPage");
        assertEquals(List.of("save", "commit", "sse", "save", "commit", "sse"), data.order);
    }

    private void disabled(String value) throws Exception {
        start(value);
        subscribe("subscribe");
        batch("hit");
        call("pull");
        call("state");
        call("empty");
        verify(cameras, never()).lockAlarmSource(any(), any());
        verifyNoInteractions(bus);
    }

    @Test
    void missingPropertyKeepsSessionOnly() throws Exception {
        disabled(null);
    }

    @Test
    void explicitFalseKeepsSessionOnly() throws Exception {
        disabled("false");
    }

    @Test
    void equivalentInstantsAndDataOrderDoNotDuplicateAlarms() throws Exception {
        start("true");
        subscribe("subscribe");
        batch("hit");
        call("pull");
        batch("same");
        call("repeat");
        call("page");
        data.committed.get(0).setAckStatus(1);
        subscribe("peerSubscribe");
        batch("hit");
        call("peerPull");
        assertEquals(1, data.committed.get(0).getAckStatus());
        assertEquals(1, data.committed.size());
        verify(bus).publish(any());
    }

    @Test
    void oneBatchAcceptsDistinctAlarmsAndPublishesOnlyAfterCommit() throws Exception {
        start("true");
        subscribe("subscribe");
        batch("hit", "same", "input");
        call("singleBatch");
        call("inputPage");
        call("detail");
        assertEquals(List.of("save", "save", "commit", "sse", "sse"), data.order);
        assertFalse(data.committed.get(0).getExtend().contains("north"));
    }

    @Test
    void simultaneousOperatorsUseOnePersistedIdentity() throws Exception {
        start("true");
        subscribe("subscribe");
        subscribe("peerSubscribe");
        batch("hit");
        batch("hit");
        data.contenders = new CountDownLatch(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> { call("pull"); return true; });
            var b = pool.submit(() -> { call("peerPull"); return true; });
            assertTrue(a.get(10, TimeUnit.SECONDS));
            assertTrue(b.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        call("page");
        verify(rows).save(any());
        verify(bus).publish(any());
        assertEquals(2, data.order.stream().filter("commit"::equals).count());
    }

    @Test
    void inFlightPullRejectsSecondOperationOnSameSession() throws Exception {
        start("true");
        subscribe("subscribe");
        batch("hit");
        var busy = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        duringPull = () -> {
            busy.countDown();
            assertTrue(resume.await(5, TimeUnit.SECONDS));
        };
        var pool = Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> { call("pull"); return true; });
            assertTrue(busy.await(5, TimeUnit.SECONDS));
            call("busy");
            resume.countDown();
            assertTrue(first.get(10, TimeUnit.SECONDS));
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
        call("page");
        verify(bus).publish(any());
    }

    @Test
    void commitFailureRetriesOnEmptyPollWithoutReplayingNotices() throws Exception {
        start("true");
        subscribe("subscribe");
        data.failCommit = true;
        batch("hit");
        call("pull");
        call("state");
        call("empty");
        assertEquals(List.of("save", "rollback"), data.order);
        data.failCommit = false;
        batch();
        call("pull");
        call("page");
        call("detail");
        batch("hit");
        call("again");
        call("page");
        assertEquals(List.of("save", "rollback", "save", "commit", "sse", "commit"), data.order);
    }

    @Test
    void deniedCallsCannotReachDeviceOrOtherOperatorsSession() throws Exception {
        start("true");
        call("unauthorized");
        call("forbidden");
        call("noRead");
        verify(cameras, never()).get(any());
        verifyNoInteractions(rows);
        subscribe("subscribe");
        call("idle");
        call("noSession");
        advanceClock = true;
        call("expired");
        registration = null;
        call("absent");
        verifyNoInteractions(bus, rows);
    }

    @Test
    void unknownAndInactiveEventsRemainOnlyInSession() throws Exception {
        start("true");
        subscribe("subscribe");
        batch("inactive", "badClock", "unknown", "missing", "badValue", "noTopic");
        call("invalid");
        badLease = true;
        batch("hit");
        call("badLease");
        call("empty");
        verify(cameras, never()).lockAlarmSource(any(), any());
        verifyNoInteractions(bus);
    }

    private void ignoredPull() throws Exception {
        subscribe("subscribe");
        batch("hit");
        call("pull");
        call("empty");
        verifyNoInteractions(bus);
        verify(rows, never()).save(any());
    }

    @Test
    void missingAssetIsNotACamera() throws Exception {
        start("true");
        source = null;
        ignoredPull();
    }

    @Test
    void differentProtocolIsNotAnOnvifAsset() throws Exception {
        start("true");
        source = new AlarmSource(registration, source.deviceId(), 1, source.node(), source.host(), source.port());
        ignoredPull();
    }

    @Test
    void mismatchedAssetNodeCannotPublish() throws Exception {
        start("true");
        source = new AlarmSource(registration, source.deviceId(), source.type(), "other", source.host(), source.port());
        ignoredPull();
    }

    @Test
    void foreignChannelCannotPublish() throws Exception {
        start("true");
        association = new CascadeAssociation(source.type(), registration.id(), registration.id(), false, true);
        ignoredPull();
    }

    @Test
    void deletionDuringPullCannotPublish() throws Exception {
        start("true");
        duringPull = () -> registration = null;
        ignoredPull();
    }

    @Test
    void changedEndpointDuringPullCannotPublish() throws Exception {
        start("true");
        duringPull = () -> {
            var changed = new RegistrationRow(registration.id(), registration.label(), source.node(), sdk.get("service").asText());
            source = new AlarmSource(changed, source.deviceId(), source.type(), source.node(), source.host(), source.port());
        };
        ignoredPull();
    }

    @Test
    void oldSubscriptionCannotFollowANodeMove() throws Exception {
        start("true");
        subscribe("subscribe");
        registration = new RegistrationRow(registration.id(), registration.label(), "other", registration.endpoint());
        source = new AlarmSource(registration, source.deviceId(), source.type(), "other", source.host(), source.port());
        batch("hit");
        call("pull");
        call("empty");
        verify(cameras, never()).lockAlarmSource(any(), any());
    }

    @Test
    void labCallsAreExcludedEvenWithAnIdenticalRegistration() throws Exception {
        start("true");
        var events = beans.getBean(OnvifEventService.class);
        var camera = beans.getBean(OnvifRegistry.class).get(registration.id());
        try (var device = device()) {
            events.subscribe(camera, "lab", null);
            batch("positive");
            assertEquals(contract.at("/http/shortMotion/response/data"),
                json.readTree(json.writeValueAsBytes(events.pull(camera, "lab", null))));
        }
        verify(cameras, never()).lockAlarmSource(any(), any());
        verifyNoInteractions(bus);
        subscribe("subscribe");
        batch("positive");
        call("shortMotion");
        call("page");
    }

    @Test
    void loopbackRegistrationIsExcludedFromUnifiedAlarms() throws Exception {
        loopback = true;
        start("true");
        ignoredPull();
        verify(cameras, never()).lockAlarmSource(any(), any());
    }

    @Test
    void sseFailureDoesNotRepeatCommittedInsert() throws Exception {
        start("true");
        doThrow(new IllegalStateException("delivery")).when(bus).publish(any());
        subscribe("subscribe");
        batch("hit");
        call("pull");
        batch("same");
        call("repeat");
        call("page");
        verify(bus).publish(any());
        verify(rows).save(any());
    }
}
