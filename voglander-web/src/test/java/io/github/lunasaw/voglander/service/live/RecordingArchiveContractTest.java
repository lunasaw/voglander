package io.github.lunasaw.voglander.service.live;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.entity.RecordingArchiveDO;
import io.github.lunasaw.voglander.repository.mapper.RecordingArchiveMapper;
import io.github.lunasaw.voglander.web.api.live.controller.RecordingArchiveContentController;
import io.github.lunasaw.voglander.web.api.live.controller.RecordingArchiveController;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/** Apifox Voglander 6629203 / 6336767, scenario 9186217, exported 2026-12-19T15:42:34Z. */
class RecordingArchiveContractTest {
    private static final String BASE = "/api/v1/recording-archives/";
    private static final String INPUT = "c403a0d9f328a32ca8fee527acb4558fd0903f4f6442a82631c93d669527d847";
    private static final String PLAN = "plan_3a2fca347819afbd2c7d778a9007955d_" + "1".repeat(32);
    private static final String CAMERA = "onvif_cloud_40b5d349d608bc7c92d86dd07414b2f3";
    private final RecordingArchiveMapper storage = mock(RecordingArchiveMapper.class);
    private final Map<String, RecordingArchiveDO> rows = new HashMap<>();
    private final Map<String, Integer> scans = new HashMap<>();
    private final Map<String, String> bindings = new HashMap<>();
    private final RecordingArchiveMount mount = mock(RecordingArchiveMount.class);
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final UserManager users = mock(UserManager.class);
    private final OnvifDeviceManager cameras = mock(OnvifDeviceManager.class);
    private final DeviceChannelManager channels = mock(DeviceChannelManager.class);
    private final Clock clock = mock(Clock.class);
    private final byte[] video = new byte[1024];
    private int pins;
    private boolean empty;
    private boolean plan;
    private boolean unfinished;
    private boolean unavailable;
    private boolean crossExpiry;
    private String generation = "1".repeat(64);
    private MockMvc mvc;
    private JSONObject requests;
    private JSONObject responses;

    @BeforeEach
    void setup() throws Exception {
        try (var resource = getClass().getResourceAsStream("/recording-archives/482.json")) {
            assertNotNull(resource);
            var bytes = resource.readAllBytes();
            assertEquals(INPUT, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            var source = JSON.parseObject(bytes);
            requests = source.getJSONObject("requests");
            responses = source.getJSONObject("responses");
        }
        var scope = request("index");
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("admin")).thenReturn(user(1L));
        when(auth.getUserByToken("member")).thenReturn(user(2L));
        when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(true);
        when(users.hasEnabledUserGrant(1L, "Media:Onvif:List")).thenReturn(true);
        when(users.hasEnabledUserGrant(1L, "Media:Onvif:Operate")).thenReturn(true);
        var devices = mock(DeviceManager.class);
        var device = new DeviceDTO();
        device.setDeviceId(scope.getString("deviceId"));
        device.setType(1);
        when(devices.getDtoByDeviceId(device.getDeviceId())).thenReturn(device);
        var channel = new DeviceChannelDTO();
        channel.setDeviceId(device.getDeviceId());
        channel.setChannelId(scope.getString("channelId"));
        when(channels.getDtoByDeviceId(channel.getDeviceId(), channel.getChannelId())).thenReturn(channel);
        var camera = request("indexOnvif").getString("deviceId");
        when(cameras.get(camera)).thenReturn(new OnvifDeviceManager.Registration(camera, "camera", "node-a", "synthetic"));
        var properties = new RecordingArchiveProperties();
        for (String name : List.of("index", "indexB")) {
            var node = new MediaNodeDTO();
            node.setId("index".equals(name) ? 1L : 2L);
            node.setEnabled(true);
            node.setServerId(request(name).getString("nodeId"));
            when(nodes.getDTOByServerId(node.getServerId())).thenReturn(node);
            properties.getRoots().put(node.getServerId(), "/mock/" + node.getServerId());
            properties.getZones().put(node.getServerId(), "UTC");
        }
        when(clock.millis()).thenReturn(scope.getLongValue("to"));
        mockMedia(scope);
        mockRepository();
        var service = new RecordingArchiveService(new RecordingArchiveManager(storage),
            new RecordingArchiveFiles(mount, nodes, properties), users, devices, channels, cameras, "s".repeat(32), clock);
        mvc = standaloneSetup(new RecordingArchiveController(service), new RecordingArchiveContentController(service))
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
    }

    private static UserDTO user(long id) {
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(1);
        return user;
    }

    private void mockMedia(JSONObject scope) throws IOException {
        var live = "gb_live_" + scope.getString("deviceId") + "_" + scope.getString("channelId");
        var date = Instant.ofEpochMilli(scope.getLongValue("from")).atZone(ZoneOffset.UTC);
        String file = date.format(CloudRecordingService.DATE) + "-0.mp4";
        for (int i = 0; i < video.length; i++) video[i] = (byte) i;
        when(mount.identity(any())).thenAnswer(call -> {
            if (unavailable) throw new IOException("unmounted");
            return call.getArgument(0).toString();
        });
        when(mount.entries(any())).thenAnswer(call -> {
            Path path = call.getArgument(0);
            if (empty) return Stream.empty();
            if (path.endsWith("record/record-plan")) {
                return plan ? Stream.of(PLAN.substring(0, 37), PLAN, "plan_" + "f".repeat(32) + "_" + "1".repeat(32)) : Stream.empty();
            }
            if (!path.endsWith(date.toLocalDate().toString())) return Stream.empty();
            Path stream = path.getParent();
            boolean recognized = plan ? stream.endsWith("record-plan/" + PLAN)
                : stream.endsWith("rtp/" + live) || stream.endsWith("onvif-cloud/" + CAMERA);
            return recognized ? Stream.of(file, "../" + file, "unfinished.tmp") : Stream.empty();
        });
        when(mount.inspect(any())).thenAnswer(call -> {
            if (unfinished) throw new IOException("unfinished MP4");
            return new RecordingArchiveMount.Metadata(6000, video.length, generation);
        });
        when(mount.open(any(), anyString())).thenAnswer(call -> {
            assertEquals(1, pins);
            if (!generation.equals(call.getArgument(1))) throw new IOException("changed");
            return new ByteArrayInputStream(video) {
                @Override public int read(byte[] target, int offset, int length) {
                    if (crossExpiry) {
                        when(clock.millis()).thenReturn(scope.getLongValue("to") + 300001);
                        assertEquals(1, pins);
                    }
                    return super.read(target, offset, length);
                }
            };
        });
    }

    private void mockRepository() {
        when(storage.markScan(anyString(), anyInt())).thenAnswer(call -> {
            scans.put(call.getArgument(0), call.getArgument(1));
            return 1;
        });
        when(storage.completed(anyString())).thenAnswer(call -> scans.get(call.getArgument(0)));
        when(storage.markMissing(anyString(), anyString(), anyString(), anyLong(), anyLong())).thenAnswer(call -> {
            rows.values().stream().filter(row -> row.getNodeId().equals(call.getArgument(0))
                && row.getDeviceId().equals(call.getArgument(1)) && row.getChannelId().equals(call.getArgument(2))
                && row.getClosedAt() > (long) call.getArgument(3) && row.getStartedAt() < (long) call.getArgument(4)
                && "ACTIVE".equals(row.getState())).forEach(row -> row.setState("MISSING"));
            return 1;
        });
        when(storage.record(any())).thenAnswer(call -> {
            RecordingArchiveDO row = call.getArgument(0);
            var stored = rows.computeIfAbsent(row.getSegmentKey(), ignored -> row);
            if (stored.getState() == null || "MISSING".equals(stored.getState())) stored.setState("ACTIVE");
            return 1;
        });
        when(storage.find(anyString())).thenAnswer(call -> rows.get(call.getArgument(0)));
        when(storage.search(anyList(), anyString(), anyString(), anyLong(), anyLong(), any(), any(), any(), anyInt()))
            .thenAnswer(call -> {
                List<String> selected = call.getArgument(0);
                var order = Comparator.comparingLong(RecordingArchiveDO::getStartedAt)
                    .thenComparing(RecordingArchiveDO::getNodeId).thenComparing(RecordingArchiveDO::getSegmentKey);
                var after = rows.get(call.getArgument(7));
                if (after != null) {
                    assertEquals(Long.valueOf(after.getStartedAt()), call.getArgument(5, Long.class));
                    assertEquals(after.getNodeId(), call.getArgument(6));
                }
                return rows.values().stream().filter(row -> "ACTIVE".equals(row.getState())
                        && selected.contains(row.getNodeId()) && row.getDeviceId().equals(call.getArgument(1))
                        && row.getChannelId().equals(call.getArgument(2)) && row.getClosedAt() > (long) call.getArgument(3)
                        && row.getStartedAt() < (long) call.getArgument(4) && (after == null || order.compare(row, after) > 0))
                    .sorted(order).limit((int) call.getArgument(8)).toList();
            });
        when(storage.protect(anyString(), anyLong())).thenAnswer(call -> {
            var row = rows.get(call.getArgument(0));
            if (!"ACTIVE".equals(row.getState())) return 0;
            row.setProtectedUntil(Math.max(row.getProtectedUntil(), (long) call.getArgument(1)));
            return 1;
        });
        when(storage.beginRead(anyString(), anyLong())).thenAnswer(call -> {
            var row = rows.get(call.getArgument(0));
            if (!"ACTIVE".equals(row.getState()) || row.getProtectedUntil() <= (long) call.getArgument(1)) return 0;
            pins++;
            return 1;
        });
        when(storage.endRead(anyString())).thenAnswer(call -> {
            assertEquals(1, pins--);
            return 1;
        });
    }

    private JSONObject request(String sample) {
        return JSON.parseObject(requests.getString(sample));
    }

    private static MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder builder) {
        return builder.header("Authorization", "Bearer admin");
    }

    private MockHttpServletRequestBuilder index(String sample) {
        return post(BASE + "index").contentType(MediaType.APPLICATION_JSON).content(requests.getString(sample));
    }

    private MockHttpServletRequestBuilder query(String endpoint, String sample, boolean allNodes) {
        var get = admin(get(BASE + endpoint));
        request(sample).forEach((name, value) -> {
            if (!allNodes || !"nodeId".equals(name)) get.param(name, value.toString());
        });
        return get;
    }

    private MockHttpServletRequestBuilder grant(String sample, String key) {
        return admin(post(BASE + "grant")).contentType(MediaType.APPLICATION_JSON)
            .content(requests.getString(sample).replace(request(sample).getString("key"), key));
    }

    private static MockHttpServletRequestBuilder file(String key, String ticket) {
        return get(BASE + "file/{key}", key).param("ticket", ticket);
    }

    // Only runtime-generated identifiers and tickets bind to placeholders. Compare every other field and JSON type.
    private String expect(MockHttpServletRequestBuilder request, String sample) throws Exception {
        var expected = JSON.parseObject(responses.getString(sample));
        int status = expected.getIntValue("code");
        var response = mvc.perform(request).andExpect(status().is(status == 0 ? 200 : status))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)).andReturn().getResponse();
        var actual = JSON.parseObject(response.getContentAsString(StandardCharsets.UTF_8));
        var data = actual.getJSONObject("data");
        String captured = null;
        if (data != null && data.containsKey("segments")) {
            var segments = data.getJSONArray("segments");
            var examples = expected.getJSONObject("data").getJSONArray("segments");
            assertEquals(examples.size(), segments.size());
            for (int i = 0; i < segments.size(); i++) {
                var placeholder = examples.getJSONObject(i).getString("key");
                var segment = segments.getJSONObject(i);
                var key = segment.getString("key");
                assertTrue(key.matches("[0-9a-f]{64}"));
                assertEquals(segment.getString("nodeId"), rows.get(key).getNodeId());
                assertEquals(key, bindings.computeIfAbsent(placeholder, unused -> key));
                segment.put("key", placeholder);
                if (i == 0) captured = key;
            }
        } else if (data != null && data.containsKey("ticket")) {
            captured = data.getString("ticket");
            assertTrue(captured.matches("[0-9]+\\.[A-Za-z0-9_-]{43}"));
            assertEquals("no-store", response.getHeader("Cache-Control"));
            data.put("ticket", expected.getJSONObject("data").getString("ticket"));
        }
        assertEquals(expected, actual);
        return captured;
    }

    private String first() throws Exception {
        expect(admin(index("index")), "index");
        return expect(query("list", "index", false), "list");
    }

    @Test
    void disabledByDefault() throws Exception {
        try (var context = new AnnotationConfigApplicationContext(RecordingArchiveController.class,
            RecordingArchiveContentController.class, RecordingArchiveService.class, RecordingArchiveFiles.class,
            RecordingArchiveMount.class, RecordingArchiveProperties.class)) {
            assertTrue(context.getBeansOfType(RecordingArchiveController.class).isEmpty());
            assertTrue(context.getBeansOfType(RecordingArchiveContentController.class).isEmpty());
            standaloneSetup(context.getBeansWithAnnotation(org.springframework.stereotype.Controller.class).values().toArray())
                .build().perform(index("index")).andExpect(status().isNotFound());
        }
    }

    @Test
    void rejectsAnonymousMemberBadWindowAndRevokedGrantBeforeWrites() throws Exception {
        expect(index("index"), "401");
        expect(index("index").param("token", "admin"), "401");
        expect(index("index").header("Authorization", "Bearer member"), "403");
        expect(admin(index("invalid")), "400");
        expect(admin(get(BASE + "list")), "400");
        when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(false);
        expect(admin(index("index")), "403");
        verifyNoInteractions(storage, mount);
    }

    @Test
    void failureToPersistProtectionOrReadPinDoesNotReturnATicketOrBytes() throws Exception {
        var key = first();
        doThrow(new IllegalStateException("unavailable")).when(storage).protect(eq(key), anyLong());
        expect(grant("grant", key), "503");
        assertEquals(0, rows.get(key).getProtectedUntil());
        doReturn(0).when(storage).protect(eq(key), anyLong());
        expect(grant("grant", key), "404");
        doAnswer(call -> {
            rows.get(key).setProtectedUntil(call.getArgument(1));
            return 1;
        }).when(storage).protect(eq(key), anyLong());
        var ticket = expect(grant("grant", key), "grant");
        doReturn(0).when(storage).beginRead(eq(key), anyLong());
        mvc.perform(file(key, ticket)).andExpect(status().isNotFound()).andExpect(content().bytes(new byte[0]));
        verify(mount, never()).open(any(), anyString());
    }

    @Test
    void revokedChannelOrPrivilegeBlocksExistingTicketsAndFurtherIndexWrites() throws Exception {
        var key = first();
        var ticket = expect(grant("grant", key), "grant");
        when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(false);
        expect(query("list", "index", false), "403");
        mvc.perform(file(key, ticket)).andExpect(status().isNotFound());
        when(users.hasEnabledUserGrant(1L, "Device:Cmd:Live")).thenReturn(true);
        when(channels.getDtoByDeviceId(anyString(), anyString())).thenReturn(null);
        expect(admin(index("index")), "404");
        expect(grant("grant", key), "404");
        mvc.perform(file(key, ticket)).andExpect(status().isNotFound());
        verify(storage, times(1)).record(any());
        verify(mount, never()).open(any(), anyString());
    }

    @Test
    void sameNamedFilesOverlapButKeepSeparateCursorsAndTickets() throws Exception {
        var a = first();
        expect(admin(index("indexB")), "index");
        expect(query("list", "index", true), "multi");
        expect(query("timeline", "index", false), "timeline");
        expect(query("timeline", "index", true), "overlap");
        var b = expect(query("list", "index", true).param("afterKey", a), "pageB");
        assertNotEquals(a, b);
        assertEquals(rows.get(a).getFileName(), rows.get(b).getFileName());
        expect(query("list", "index", false).param("afterKey", b), "400");
        expect(grant("grant", b), "404");
        var ticket = expect(grant("grant", a), "grant");
        mvc.perform(file(b, ticket)).andExpect(status().isNotFound()).andExpect(content().bytes(new byte[0]));
        assertEquals(0, rows.get(b).getProtectedUntil());
        assertEquals(clock.millis() + 300000, rows.get(a).getProtectedUntil());
        expect(admin(index("index")), "index");
        assertEquals(2, rows.size());
        assertEquals(clock.millis() + 300000, rows.get(a).getProtectedUntil());
        mvc.perform(file(a, ticket)).andExpect(status().isOk()).andExpect(content().bytes(video))
            .andExpect(content().contentType("video/mp4")).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(header().string("Referrer-Policy", "no-referrer")).andExpect(header().string("Accept-Ranges", "bytes"));
        assertEquals(0, pins);
    }

    @Test
    void rangeBoundariesAndReadPinOutliveTicket() throws Exception {
        var key = first();
        var ticket = expect(grant("grant", key), "grant");
        mvc.perform(file(key, ticket).header("Range", "bytes=0-15")).andExpect(status().isPartialContent())
            .andExpect(header().string("Content-Range", "bytes 0-15/1024"))
            .andExpect(header().string("Content-Length", "16")).andExpect(content().bytes(Arrays.copyOf(video, 16)));
        mvc.perform(file(key, ticket).header("Range", "bytes=-3")).andExpect(status().isPartialContent())
            .andExpect(content().bytes(Arrays.copyOfRange(video, 1021, 1024)));
        for (String invalid : List.of("bytes=2048-2050", "bytes=0-1,2-3")) {
            mvc.perform(file(key, ticket).header("Range", invalid)).andExpect(status().isRequestedRangeNotSatisfiable())
                .andExpect(header().string("Content-Range", "bytes */1024")).andExpect(content().bytes(new byte[0]));
        }
        mvc.perform(file(key, "0" + ticket)).andExpect(status().isNotFound());
        crossExpiry = true;
        mvc.perform(file(key, ticket)).andExpect(status().isOk()).andExpect(content().bytes(video));
        assertTrue(clock.millis() > rows.get(key).getProtectedUntil());
        mvc.perform(file(key, ticket)).andExpect(status().isNotFound()).andExpect(content().bytes(new byte[0]));
        assertEquals(0, pins);
    }

    @Test
    void unavailableOrUnfinishedNeverReportsCompleteGapsOrDropsOldRecords() throws Exception {
        unavailable = true;
        expect(admin(index("index")), "503");
        assertTrue(scans.isEmpty());
        unavailable = false;
        unfinished = true;
        expect(admin(index("index")), "partialIndex");
        expect(query("timeline", "index", false), "partialTimeline");
        unfinished = false;
        var key = first();
        unfinished = true;
        expect(admin(index("index")), "partialIndex");
        assertEquals("ACTIVE", rows.get(key).getState());
        expect(grant("grant", key), "404");
        empty = true;
        expect(admin(index("index")), "emptyIndex");
        expect(query("list", "index", false), "empty");
        expect(query("timeline", "index", false), "emptyTimeline");
        assertEquals("MISSING", rows.get(key).getState());
        expect(grant("grant", key), "404");
    }

    @Test
    void changesOfGenerationOrRegistrationDenyAccess() throws Exception {
        var key = first();
        var ticket = expect(grant("grant", key), "grant");
        generation = "2".repeat(64);
        expect(grant("grant", key), "404");
        mvc.perform(file(key, ticket)).andExpect(status().isNotFound()).andExpect(content().bytes(new byte[0]));
        assertEquals(0, pins);
        expect(admin(index("index")), "index");
        assertEquals("MISSING", rows.get(key).getState());
        bindings.clear();
        var replacement = expect(query("list", "index", false), "list");
        assertNotEquals(key, replacement);
        var next = expect(grant("grant", replacement), "grant");
        nodes.getDTOByServerId("node-a").setId(99L);
        expect(grant("grant", replacement), "404");
        mvc.perform(file(replacement, next)).andExpect(status().isNotFound());
        nodes.getDTOByServerId("node-a").setEnabled(false);
        expect(admin(index("index")), "404");
        expect(query("list", "index", false), "404");
    }

    @Test
    void dedicatedPlanRunCanBeIndexedAndPlayedUntilItsClaim() throws Exception {
        plan = true;
        var key = first();
        var segment = rows.get(key);
        assertEquals("record-plan", segment.getApp());
        assertEquals(PLAN, segment.getStream());
        var ticket = expect(grant("grant", key), "grant");
        mvc.perform(file(key, ticket)).andExpect(status().isOk()).andExpect(content().bytes(video));
        segment.setState("DELETING");
        expect(grant("grant", key), "404");
        mvc.perform(file(key, ticket)).andExpect(status().isNotFound());
    }

    @Test
    void onvifRequiresExactRegisteredProfileStreamAndCurrentPermissions() throws Exception {
        expect(admin(index("indexOnvif")), "index");
        var key = expect(query("list", "indexOnvif", false), "listOnvif");
        assertEquals(CAMERA, rows.get(key).getStream());
        var ticket = expect(grant("grantOnvif", key), "grant");
        mvc.perform(file(key, ticket)).andExpect(status().isOk()).andExpect(content().bytes(video));
        when(users.hasEnabledUserGrant(1L, "Media:Onvif:Operate")).thenReturn(false);
        expect(admin(index("indexOnvif")), "403");
        expect(grant("grantOnvif", key), "403");
        mvc.perform(file(key, ticket)).andExpect(status().isNotFound());
        when(users.hasEnabledUserGrant(1L, "Media:Onvif:Operate")).thenReturn(true);
        var camera = request("indexOnvif").getString("deviceId");
        when(cameras.get(camera)).thenReturn(new OnvifDeviceManager.Registration(camera, "camera", "node-b", "synthetic"));
        expect(admin(index("indexOnvif")), "404");
        expect(grant("grantOnvif", key), "404");
        mvc.perform(file(key, ticket)).andExpect(status().isNotFound());
    }
}
