package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore.Metadata;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore.Point;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore.Row;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.web.api.business.sip.SipBusinessSettings;
import io.github.lunasaw.voglander.web.api.business.sip.SipBusinessSettingsController;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettingsController;
import io.github.lunasaw.voglander.web.api.device.map.AmapProxyController;
import io.github.lunasaw.voglander.web.api.device.map.DeviceMapController;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeCapabilitiesController;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import io.github.lunasaw.voglander.web.api.medianode.MediaPreviewController;
import io.github.lunasaw.voglander.web.api.medianode.assembler.MediaNodeWebAssembler;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.entity.ServerResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class OperationalSettingsContractTest extends WorkflowReplay {
    private static final String A = "34020000001320007801";
    private static final String B = "34020000001320007802";
    private final String storageKey = UUID.randomUUID().toString();
    private final HttpClient provider = mock(HttpClient.class);
    private final Map<String, MediaNodeDTO> nodes = new HashMap<>();
    private final MediaNodeManager manager = mock(MediaNodeManager.class);
    private final ByteArrayOutputStream offer = new ByteArrayOutputStream();
    private JsonNode upstream;
    private int forwarded;

    OperationalSettingsContractTest() throws Exception {
        super("settings-287.json", "375f29c82de7fdb50330df7cb4b06eae91b61207dd2305c200ae45cb4a1a8ce0");
        admin.setPermissions(List.of("Media:Node:List", "Media:List:Query"));
        vars.put("qaStamp", "1700000000287");
        vars.put("vglMapReferrer", "https://localhost/map");
        for (String key : List.of("mockNode", "qaRouteKey", "qaRouteNext", "qaMapSec", "qaMapNext", "mapSecA", "mapRoute",
            "sipFirst", "sipNext", "sipNoKey", "sipDamaged"))
            vars.put(key, key.startsWith("sip") ? "Synth-" + UUID.randomUUID() : UUID.randomUUID().toString().replace("-", ""));
    }

    private List<?> mediaControllers() {
        when(manager.getDTOByServerId(anyString())).thenAnswer(i -> nodes.get(i.getArgument(0, String.class)));
        when(manager.createMediaNode(any())).thenAnswer(i -> {
            MediaNodeDTO dto = i.getArgument(0);
            dto.setId(1L);
            assertNull(nodes.put(dto.getServerId(), dto));
            return dto.getId();
        });
        when(manager.deleteMediaNodeByServerId(anyString())).thenAnswer(i -> nodes.remove(i.getArgument(0, String.class)) != null);
        doAnswer(i -> {
            nodes.get(i.getArgument(0, String.class)).setStatus(i.getArgument(1));
            return null;
        }).when(manager).updateNodeStatus(anyString(), anyInt(), isNull());
        var node = new MediaNodeController();
        setField(node, "mediaNodeManager", manager);
        setField(node, "mediaNodeWebAssembler", new MediaNodeWebAssembler());
        return List.of(advised(node), advised(new MediaNodeCapabilitiesController(manager)), new MediaPreviewController(manager, auth));
    }

    @Test
    void nodeCapabilityFilterProtocolCountsAndRemoval() throws Exception {
        var paths = cases.at("/9147862/2/expected");
        ServerResponse<List<String>> api = mock(ServerResponse.class);
        when(api.getCode()).thenReturn(0);
        when(api.getData()).thenReturn(List.of(paths.get(1).asText(), paths.get(0).asText(), paths.get(1).asText(), "/other"));
        try (var zlm = mockStatic(ZlmRestService.class)) {
            zlm.when(() -> ZlmRestService.getApiList(anyString(), eq(vars.get("mockNode")))).thenReturn(api);
            zlm.when(() -> ZlmRestService.doApi(anyString(), eq(vars.get("mockNode")), eq(paths.get(1).asText()), anyMap()))
                .thenReturn(JSON.writeValueAsString(Map.of("code", 0, "data", List.of(1, 2))));
            run(mediaControllers(), 9147862);
        }
        assertTrue(nodes.isEmpty());
        assertEquals(9, calls.size());
    }

    @Test
    void mediaPreviewStreamsAndForwardsOfferThenReleasesConnections() throws Exception {
        var controllers = mediaControllers();
        run(controllers, 9147919);
        byte[] header = new byte[] {70, 76, 86, 1, 5, 0, 0, 0, 9, 0, 0, 0, 0};
        var answer = cases.at("/9148037/5/expected").asText().getBytes(StandardCharsets.UTF_8);
        // Intercept the JDK HTTP transport only. URL construction remains real, including the application class loader.
        Class<? extends HttpURLConnection> type = Class.forName("sun.net.www.protocol.http.HttpURLConnection")
            .asSubclass(HttpURLConnection.class);
        try (var connections = mockConstruction(type, (connection, context) -> {
            String args = context.arguments().toString();
            if (args.contains("/live/qa.live.flv")) {
                when(connection.getResponseCode()).thenReturn(200);
                when(connection.getContentType()).thenReturn("video/x-flv");
                when(connection.getInputStream()).thenReturn(new ByteArrayInputStream(header));
            } else if (args.contains("/index/api/whep")) {
                when(connection.getOutputStream()).thenReturn(offer);
                when(connection.getResponseCode()).thenReturn(201);
                when(connection.getInputStream()).thenReturn(new ByteArrayInputStream(answer));
            }
        })) {
            assertTrue(mockingDetails(URI.create("http://127.0.0.1/").toURL().openConnection()).isMock());
            run(controllers, 9148037);
            assertEquals(3, connections.constructed().size());
            var rtc = connections.constructed().get(2);
            verify(rtc).setRequestMethod("POST");
            verify(rtc).disconnect();
            verify(connections.constructed().get(1)).disconnect();
        }
        var expected = JSON.readTree(cases.at("/9148037/5/body").asText()).required("sdp").asText();
        assertEquals(expected, offer.toString(StandardCharsets.UTF_8));
        assertTrue(nodes.isEmpty());
        assertEquals(15, calls.size());
    }

    private List<?> sip(Path file, String key, boolean restarted) {
        var entry = cases.at(restarted ? "/9147977/1/expected" : "/9147958/1/expected");
        var settings = new SipBusinessSettings(file.toString(), key, entry.get("serverHost").asText(),
            entry.get("serverPort").asInt(), entry.get("serverId").asText(), entry.get("deviceId").asText(),
            restarted ? vars.get("sipNext") : "", entry.get("revision").asText(), 5061);
        return List.of(new SipBusinessSettingsController(auth, settings));
    }

    @Test
    void sipPasswordEditsWithoutJwtUseTheNormalSaveAndReadback(@TempDir Path root) throws Exception {
        // The original no-key request now follows the successful save contract, including readback.
        vars.put("sipFirst", vars.get("sipNoKey"));
        assertEquals(expand(cases.at("/9147991/2/body").asText()), expand(cases.at("/9147961/2/body").asText()));
        var file = root.resolve("no-key");
        run(sip(file, "", false), 9147961);
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        assertTrue(Files.readAllLines(file).get(5).equals("plain:" + vars.get("sipNext")));
        run(sip(file, "", true), 9147977);
        assertEquals(cases.get("9147961").size() + cases.get("9147977").size(), calls.size());
    }

    @Test
    void sipRevisionRotationRestartAndDamageRecovery(@TempDir Path root) throws Exception {
        var file = root.resolve("sip");
        run(sip(file, storageKey, false), 9147958, 9147959, 9147960, 9147961);
        byte[] saved = Files.readAllBytes(file);
        assertTrue(Files.readAllLines(file).get(5).equals("plain:" + vars.get("sipNext")));
        run(sip(file, storageKey, true), 9147977);
        Files.writeString(file, "invalid");
        run(sip(file, storageKey, true), 9147982);
        assertEquals("invalid", Files.readString(file));
        Files.write(file, saved);
        run(sip(file, storageKey, true), 9147984);
        assertEquals(69, calls.size());
    }

    private List<?> maps(Path file, String key) {
        var settings = new AmapBusinessSettings("", "", file.toString(), key);
        var proxy = new AmapProxyController(settings);
        setField(proxy, "client", provider);
        var rows = mock(DevicePositionQueryStore.class);
        var first = new Row(new Metadata(A, null, null), "Synthetic Map A", 1, 1,
            new Point("121.4001234", "31.1905678"), null, null, false);
        var latest = new Row(first.metadata(), first.name(), 1, 1, new Point("121.4321234", "31.2084567"), null, null, false);
        var other = new Row(new Metadata(B, null, null), "Synthetic Map B", 1, 1, new Point(null, null), null, null, false);
        when(rows.overview(any())).thenReturn(List.of(latest, other));
        when(rows.receivedBy(anyString(), any(), any())).thenAnswer(i -> {
            long millis = i.getArgument(1, LocalDateTime.class).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            if (millis < 1735689600000L) return null;
            if (B.equals(i.getArgument(0))) return other;
            return millis < 1736812800000L ? first : latest;
        });
        var map = new DeviceMapController(auth, new DevicePositionQueryManager(rows), settings,
            mock(ImageCollectionRegionService.class), mock(TianyanRegionCatalog.class), "WGS84", "camera=" + A + ",no_fix=" + B);
        return List.of(map, proxy, new AmapBusinessSettingsController(auth, settings, true));
    }

    @Test
    void amapCredentialsPersistRotateAndClearIndependently(@TempDir Path root) throws Exception {
        Path file = root.resolve("amap");
        run(maps(file, storageKey), 9147965, 9147966, 9147967);
        assertFalse(Files.readString(file).contains(vars.get("qaMapNext")));
        run(maps(file, storageKey), 9147978, 9147986);
        run(maps(root.resolve("no-key"), ""), 9147992);
        assertFalse(Files.exists(root.resolve("no-key")));
        verifyNoInteractions(provider);
        assertEquals(60, calls.size());
    }

    @Test
    void positionHistoryAndFourProviderRoutesRespectConfiguredKey(@TempDir Path root) throws Exception {
        when(provider.send(any(), any(HttpResponse.BodyHandler.class))).thenAnswer(i -> {
            var outbound = i.getArgument(0, HttpRequest.class);
            assertTrue(outbound.uri().getRawQuery().contains("jscode=" + vars.get("mapSecA")));
            assertTrue(outbound.uri().getRawQuery().contains("key=map_test_A"));
            assertEquals("https", outbound.uri().getScheme());
            assertTrue(upstream.get("path").asText().startsWith("/_AMapService" + outbound.uri().getPath()));
            var origin = mock(HttpResponse.class);
            when(origin.statusCode()).thenReturn(200);
            when(origin.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type", List.of(upstream.get("providerType").asText())), (k,v) -> true));
            when(origin.body()).thenReturn(new ByteArrayInputStream(upstream.required("providerBody").asText().getBytes(StandardCharsets.UTF_8)));
            forwarded++;
            return origin;
        });
        run(maps(root.resolve("map"), storageKey), 9148100, 9148101);
        run(maps(root.resolve("mismatch"), storageKey), 9148107);
        assertEquals(5, forwarded);
        assertEquals(31, calls.size());
    }

    @Override
    void before(int scenario, JsonNode step, MockHttpServletRequestBuilder request) {
        upstream = step;
    }

    @Override
    void check(int scenario, JsonNode step, JsonNode response) {
        String path = step.get("path").asText();
        var data = response.path("data");
        if (step.has("reveal")) {
            assertEquals(1, data.size());
            assertTrue(vars.get(step.get("reveal").asText()).equals(data.required("password").asText()));
        } else if (path.endsWith("/password") && step.get("code").intValue() == 0) {
            assertEquals(1, data.size());
            assertTrue(vars.get("sipNext").equals(data.required("password").asText()));
            assertTrue(data.get("password").asText().matches("^Synth-[a-f0-9-]{36}$"));
        } else if (path.startsWith("/business-settings/")) {
            for (var variable : vars.entrySet()) {
                if (variable.getValue().length() >= 32) assertFalse(response.toString().contains(variable.getValue()));
            }
        }
        if (step.get("code").intValue() != 0) return;
        if (path.endsWith("/protocols")) {
            assertEquals("available", data.at("/rtpReceivers/status").asText());
            assertEquals(2, data.at("/rtpReceivers/count").intValue());
            assertEquals("unsupported", data.at("/webrtcRooms/status").asText());
            assertTrue(data.required("rtpSenderQuery").booleanValue());
        }
        if (path.equals("/api/v1/mediaNode/insert")) {
            assertTrue(data.asLong() > 0);
            vars.put("medNode", data.asText());
        }
        if (path.startsWith("/api/v1/mediaNode/getByServerId")) {
            assertEquals(vars.get("medNode"), data.required("id").asText());
            assertEquals("qa-media", data.required("serverId").asText());
            assertEquals(1, data.required("status").asInt());
            assertTrue(data.required("enabled").booleanValue());
        }
        if (path.equals("/api/v1/device-map")) {
            assertEquals(scenario == 9148100 ? "" : "map_test_A", data.required("webKey").asText());
            assertEquals("WGS84", data.required("coordinateSystem").asText());
            assertEquals(A, data.at("/bindings/camera").asText());
            assertEquals(B, data.at("/bindings/no_fix").asText());
            assertEquals(2, data.required("devices").size());
            assertEquals(A, data.at("/devices/0/deviceId").asText());
            assertEquals(121.4321234, data.at("/devices/0/raw/0").doubleValue());
            assertEquals(B, data.at("/devices/1/deviceId").asText());
            assertTrue(data.at("/devices/1/raw").isNull());
        }
        if (path.startsWith("/api/v1/device-map/position-at")) {
            int n = step.get("step").intValue();
            if (n == 10 || n == 11) {
                assertEquals(A, data.required("deviceId").asText());
                assertEquals("WGS84", data.required("coordinateSystem").asText());
                assertEquals("GB28181", data.required("protocol").asText());
                assertEquals(n == 10 ? 121.4001234 : 121.4321234, data.at("/raw/0").doubleValue());
                assertEquals(n == 10 ? 31.1905678 : 31.2084567, data.at("/raw/1").doubleValue());
            } else if (n == 16) {
                assertEquals(B, data.required("deviceId").asText());
                assertTrue(data.required("raw").isNull());
            } else assertTrue(data.isNull() || data.isMissingNode());
        }
    }

    @Override
    void binary(String id, JsonNode step, MockHttpServletResponse response) throws Exception {
        if (id.equals("9148037.5")) {
            assertEquals("video/x-flv", response.getContentType());
            assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
            assertEquals("no", response.getHeader("X-Accel-Buffering"));
            assertEquals(13, response.getContentAsByteArray().length);
            assertEquals("FLV", new String(response.getContentAsByteArray(), 0, 3, StandardCharsets.US_ASCII));
            assertEquals(1, response.getContentAsByteArray()[3]);
        } else if (step.has("providerBody")) {
            assertTrue(response.getContentType().startsWith(step.get("providerType").asText()), id);
            assertEquals(step.get("providerBody").asText(), response.getContentAsString(StandardCharsets.UTF_8), id);
        } else {
            assertEquals(400, response.getStatus());
            assertEquals(0, response.getContentAsByteArray().length);
            assertNull(response.getHeader("Cache-Control"));
            assertNull(response.getHeader("ETag"));
            assertNull(response.getHeader("Location"));
            assertNull(response.getContentType());
        }
    }
}
