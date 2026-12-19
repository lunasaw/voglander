package io.github.lunasaw.voglander.web.api.recording;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.live.CaptureReferences;
import io.github.lunasaw.voglander.service.live.RecordingReference;
import io.github.lunasaw.voglander.service.recording.PlanRecorder;
import io.github.lunasaw.voglander.service.recording.RecordingPlanDispatcher;
import io.github.lunasaw.voglander.service.recording.RecordingPlanHandler;
import io.github.lunasaw.voglander.service.recording.RecordingPlans;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.web.api.onvif.PlanCameraFixture;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.zlm.api.ZlmRestService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionOperations;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Same-byte Apifox export. The only HTTP calls are through the real MVC routes with mocked external boundaries. */
class RecordingPlanContractTest {
    private static final String API = "/api/v1/recording-plans";
    private static final String DIGEST = "f104021bc1169e070173a9a2e240ea03ae3cf81ac10737062c4036aca6600033";
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = mock(Clock.class);
    private final RecordingPlanRows db = new RecordingPlanRows();
    private final RecordingPlanManager manager = new RecordingPlanManager(db.mapper);
    private final AuthService auth = mock(AuthService.class);
    private final UserManager users = mock(UserManager.class);
    private final DeviceManager devices = mock(DeviceManager.class);
    private final DeviceChannelManager channels = mock(DeviceChannelManager.class);
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final PlanLiveFixture viewer = new PlanLiveFixture();
    private final RecordingReference live = viewer.player;
    private final BizTaskCreateService tasks = mock(BizTaskCreateService.class);
    private final Queue<TaskCreateCommand> submitted = new ArrayDeque<>();
    private final Map<String, String> proxies = new HashMap<>();
    private final LongTaskContext worker = mock(LongTaskContext.class);
    private final UserDTO actor = new UserDTO();
    private final MediaNodeDTO node = new MediaNodeDTO();
    private JsonNode samples;
    private PlanCameraFixture camera;
    private RecordingPlans plans;
    private RecordingPlanDispatcher dispatcher;
    private MockMvc http;
    private MockedStatic<ZlmRestService> zlm;
    private boolean lostReply;
    private boolean failDelete;
    private boolean checkStarting;

    @BeforeEach
    void setup() throws Exception {
        byte[] export;
        try (var in = getClass().getResourceAsStream("/recording-plans-483.json")) {
            export = in.readAllBytes();
        }
        assertEquals(DIGEST, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(export)));
        samples = json.readTree(export);
        var onvif = json.readTree(input("onvif"));
        camera = new PlanCameraFixture(onvif.get("deviceId").asText(), onvif.get("channelId").asText());
        actor.setId(1L);
        actor.setStatus(1);
        when(auth.getUserByToken("session")).thenReturn(actor);
        when(users.hasEnabledUserGrant(eq(1L), anyString())).thenReturn(true);
        var gb = json.readTree(input("create"));
        var device = new DeviceDTO();
        device.setDeviceId(gb.get("deviceId").asText());
        device.setType(1);
        var channel = new DeviceChannelDTO();
        channel.setDeviceId(device.getDeviceId());
        channel.setChannelId(gb.get("channelId").asText());
        when(devices.getDtoByDeviceId(device.getDeviceId())).thenReturn(device);
        when(channels.getDtoByDeviceId(device.getDeviceId(), channel.getChannelId())).thenReturn(channel);
        node.setId(101L);
        node.setServerId("node");
        node.setHost("media.invalid");
        node.setSecret("fixture");
        node.setEnabled(true);
        when(nodes.getDTOByServerId("node")).thenReturn(node);
        viewer.setup(channels, channel, () -> {
            if (checkStarting) read(1, "starting");
        });
        when(worker.heartbeat()).thenReturn(true);
        when(worker.cancellationToken()).thenReturn(mock(TaskCancellationToken.class));
        when(tasks.createResult(any())).thenAnswer(call -> {
            submitted.add(call.getArgument(0));
            return null;
        });
        plans = new RecordingPlans(manager, users, devices, channels, camera.source, clock);
        dispatcher = new RecordingPlanDispatcher(manager, plans, tasks, TransactionOperations.withoutTransaction());
        http = MockMvcBuilders.standaloneSetup(new RecordingPlanController(auth, plans))
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
        zlm = mockStatic(ZlmRestService.class);
        zlm.when(() -> ZlmRestService.doApiJson(eq("media.invalid"), eq("fixture"), anyString(), anyString()))
            .thenAnswer(call -> remote(call.getArgument(2), JSON.parseObject(call.<String>getArgument(3))));
    }

    @AfterEach void cleanup() { if (zlm != null) zlm.close(); }

    private String remote(String operation, JSONObject params) {
        String stream = params.getString("stream");
        if (operation.endsWith("/delStreamProxy")) {
            String key = params.getString("key");
            assertTrue(key.matches("__defaultVhost__/record-plan/plan_[a-f0-9]{32}_[a-f0-9]{32}"));
            if (failDelete) throw new IllegalStateException("unavailable");
            proxies.remove(key.substring(key.lastIndexOf('/') + 1));
        } else {
            assertEquals("record-plan", params.getString("app"));
            assertEquals("__defaultVhost__", params.getString("vhost"));
            assertTrue(stream.matches("plan_[a-f0-9]{32}_[a-f0-9]{32}"));
            switch (operation) {
                case "/index/api/getMediaList" -> {
                    var rows = proxies.containsKey(stream)
                        ? List.of(Map.of("app", "record-plan", "schema", "rtsp", "stream", stream, "vhost", "__defaultVhost__",
                            "isRecordingMP4", true)) : List.of();
                    return JSON.toJSONString(Map.of("code", 0, "data", rows));
                }
                case "/index/api/addStreamProxy" -> {
                    assertEquals(1, params.getIntValue("enable_mp4"));
                    assertNull(proxies.put(stream, params.getString("url")));
                    if (lostReply) throw new IllegalStateException("unconfirmed");
                }
                case "/index/api/stopRecord" -> assertTrue(proxies.containsKey(stream));
                default -> fail(operation);
            }
        }
        return JSON.toJSONString(Map.of("code", 0));
    }

    @Test void exportedTwelveStepScenarioAndReadbacks() throws Exception {
        check(post(API).contentType("application/json").content(input("create")), "401");
        send(get(API), null, "empty");
        check(get(API), "401");
        actor.setId(2L);
        send(post(API), "create", "403");
        actor.setId(1L);
        send(get(API), null, "empty");
        send(post(API), "invalid", "400");
        send(get(API), null, "empty");
        send(post(API), "create", "create");
        send(post(API), "create", "409");
        read(1, "create");
        send(post(API), "onvif", "onvif");
        send(get(API).queryParam("afterId", "0").queryParam("limit", "50"), null, "page");
        send(get(API), null, "page");
        send(put(API + "/1"), "edit", "edit");
        send(post(API + "/1/disable"), "stale", "409");
        read(1, "edit");
        send(post(API + "/1/disable"), "disable", "disabled");
        read(1, "disabled");
        read(2, "onvif");
        send(get(API).param("afterId", "2"), null, "empty");
        verifyNoInteractions(live);
    }

    @Test void rejectedAccessAndUnavailableSourceDoNotPersist() throws Exception {
        check(get(API).param("token", "session"), "401");
        read(1, "404");
        send(get(API).param("limit", "101"), null, "400");
        camera.identify("changed", "Profile1");
        send(post(API), "onvif", "403");
        camera.identify("original", "missing");
        send(post(API), "onvif", "404");
        when(users.hasEnabledUserGrant(1L, "Media:Onvif:Operate")).thenReturn(false);
        send(post(API), "onvif", "403");
        when(devices.getDtoByDeviceId(anyString())).thenThrow(new IllegalStateException());
        send(post(API), "create", "503");
        send(get(API), null, "empty");
    }

    @Test void fridayMidnightRestartAndExclusiveEnd() throws Exception {
        send(post(API), "create", "create");
        checkStarting = true;
        tick("2026-12-18T15:29:59Z");
        read(1, "create");
        tick("2026-12-18T15:30:00Z");
        read(1, "recording");
        String run = manager.get(1).runId();
        tick("2026-12-18T16:30:00Z");
        read(1, "recording");
        assertEquals(run, manager.get(1).runId());
        verify(live, times(1)).acquire(any(), any(), any());
        tick("2026-12-18T17:30:00Z");
        read(1, "create");
        assertTrue(proxies.isEmpty());
        verify(live).release(viewer.stream, "receipt", new CaptureReferences.Owner("recording-plan", run, 1));
        assertEquals(1, viewer.refs);
        assertTrue(viewer.receipts.isEmpty());
        verifyNoInteractions(viewer.manual);
        assertNotNull(db.runs.get(run).getClosedAt());
    }

    @Test void competingExecutionAndExpiredOwnerCannotReplaceTheNewLease() throws Exception {
        send(post(API), "create", "create");
        schedule("2026-12-18T15:30:00Z");
        var duplicate = submitted.remove();
        var owner = manager.claim(1, 1, clock.instant().toEpochMilli());
        assertNotNull(owner);
        execute(duplicate);
        assertTrue(proxies.isEmpty());
        tick("2026-12-18T15:33:00Z");
        read(1, "recording");
        assertThrows(IllegalStateException.class, () -> manager.mark(owner, null, "STOPPED",
            clock.instant().toEpochMilli(), true));
        read(1, "recording");
        assertEquals(1, proxies.size());
    }

    @Test void recoveryOfUncertainStartAndRevokedOwner() throws Exception {
        send(post(API), "create", "create");
        lostReply = true;
        assertThrows(IllegalStateException.class, () -> tick("2026-12-18T15:30:01Z"));
        read(1, "failed");
        assertEquals(1, proxies.size());
        tick("2026-12-18T15:31:01Z");
        read(1, "recording");
        verify(live, times(1)).acquire(any(), any(), any());
        when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(false);
        tick("2026-12-18T15:32:01Z");
        read(1, "403");
        assertTrue(proxies.isEmpty());
        when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(true);
        read(1, "failed");
    }

    @Test void lateTaskAndFailedStopKeepTheOriginalGenerationUntilConfirmed() throws Exception {
        send(post(API), "create", "create");
        schedule("2026-12-18T15:30:00Z");
        var stale = submitted.remove();
        send(put(API + "/1"), "edit", "edit");
        execute(stale);
        read(1, "edit");
        assertTrue(proxies.isEmpty());
        tick("2026-12-19T00:15:00Z");
        assertEquals(1, proxies.size());
        send(post(API + "/1/disable"), "disable", "stopping");
        read(1, "stopping");
        failDelete = true;
        assertThrows(IllegalStateException.class, () -> tick("2026-12-19T00:15:01Z"));
        verify(live, never()).release(any(), any(), any());
        assertEquals(1, proxies.size());
        failDelete = false;
        tick("2026-12-19T00:16:00Z");
        read(1, "disabled");
        assertTrue(proxies.isEmpty());
    }

    @Test void changedNodeAndSessionNeverAuthorizeStoppingTheReplacement() throws Exception {
        send(post(API), "create", "create");
        tick("2026-12-18T15:30:00Z");
        read(1, "recording");
        assertEquals(2, viewer.refs);
        node.setId(102L);
        assertThrows(IllegalStateException.class, () -> tick("2026-12-18T17:30:00Z"));
        read(1, "failed");
        assertEquals(1, proxies.size());
        assertEquals(2, viewer.refs);
        node.setId(101L);
        viewer.info.setEstablishmentId("later");
        assertThrows(IllegalStateException.class, () -> tick("2026-12-18T17:31:00Z"));
        read(1, "failed");
        assertEquals(2, viewer.refs);
        verifyNoInteractions(viewer.manual);
    }

    @Test void onlyExplicitOptInWithTaskRuntimeRegistersTheRoutes() {
        var contexts = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
            .withUserConfiguration(RecordingPlanController.class)
            .withBean(AuthService.class, () -> auth)
            .withBean(RecordingPlans.class, () -> plans);
        contexts.run(ctx -> assertTrue(ctx.getBeansOfType(RecordingPlanController.class).isEmpty()));
        var runtime = contexts.withPropertyValues("voglander.task.runtime-enabled=true");
        runtime.withPropertyValues("voglander.recording-plans.enabled=false")
            .run(ctx -> assertTrue(ctx.getBeansOfType(RecordingPlanController.class).isEmpty()));
        runtime.withPropertyValues("voglander.recording-plans.enabled=true").run(ctx -> {
            var app = MockMvcBuilders.standaloneSetup(ctx.getBean(RecordingPlanController.class))
                .addInterceptors(new JwtAuthInterceptor(auth)).build();
            http = app;
            send(get(API), null, "empty");
        });
    }

    @Test void independentCameraAndGbProxiesAndOnvifReauthorization() throws Exception {
        send(post(API), "create", "create");
        send(post(API), "onvif", "onvif");
        tick("2026-12-18T15:30:00Z");
        assertEquals(2, proxies.size());
        assertTrue(proxies.values().stream().anyMatch(url -> url.endsWith("@192.0.2.5/live")));
        camera.identify("changed", "Profile1");
        tick("2026-12-18T15:31:00Z");
        read(1, "recording");
        assertEquals(List.of("rtsp://media.invalid/rtp/viewer"), List.copyOf(proxies.values()));
        tick("2026-12-18T17:30:00Z");
        read(2, "onvif");
        read(1, "create");
    }

    private void schedule(String iso) {
        when(clock.instant()).thenReturn(Instant.parse(iso));
        dispatcher.submitDue();
        dispatcher.submitDue();
    }

    private void tick(String iso) {
        schedule(iso);
        while (!submitted.isEmpty()) execute(submitted.remove());
    }

    private void execute(TaskCreateCommand task) {
        var handler = new RecordingPlanHandler(manager, plans, camera.source, live, new PlanRecorder(nodes));
        handler.validate(new TaskCreateContext(task.ownerType(), task.ownerId(), task.organizationId(),
            task.subjectType(), task.subjectId()), task.payload());
        handler.execute(worker, task.payload());
    }

    private String input(String key) { return samples.required("requests").required(key).asText(); }
    private void read(long id, String expected) throws Exception { send(get(API + "/" + id), null, expected); }

    private void send(MockHttpServletRequestBuilder request, String body, String expected) throws Exception {
        if (body != null) request.contentType("application/json").content(input(body));
        check(request.header("Authorization", "Bearer session"), expected);
    }

    private void check(MockHttpServletRequestBuilder request, String expected) throws Exception {
        JsonNode response = json.readTree(samples.required("responses").required(expected).asText());
        int code = response.required("code").intValue();
        var actual = http.perform(request.with(input -> {
            input.setServletPath(input.getRequestURI());
            return input;
        })).andExpect(status().is(code == 0 ? 200 : code)).andReturn().getResponse();
        assertEquals(response, json.readTree(actual.getContentAsString(StandardCharsets.UTF_8)));
    }
}
