package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.config.CacheTestConfig;
import io.github.lunasaw.voglander.config.TestRedisConfig;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabChannelHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.web.ApplicationWeb;

@SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "server.address=127.0.0.1", "local.sip.enable=false", "local.sip.server.enabled=false",
        "local.sip.client.enabled=false", "sip.enable=false", "sse.type=local",
        "voglander.protocol-lab.enabled=true", "voglander.protocol-lab.managed-local=true",
        "voglander.bootstrap.stock-media-cluster=true", "voglander.tianyan.enabled=true",
        "voglander.tianyan.actor-ids=1,2", "voglander.tianyan.fixed-fixture-enabled=true",
        "voglander.tianyan.sample-period-seconds=2", "voglander.task.enabled=true",
        "voglander.task.runtime-enabled=true", "voglander.tianyan.amap-web-service-key=",
        "voglander.tianyan.amap-web-service-key-file=", "logging.level.root=WARN",
        "logging.level.io.github.lunasaw.voglander=WARN", "logging.level.org.mybatis=WARN",
        "mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl"
    })
@ActiveProfiles("test")
@Import({CacheTestConfig.class, TestRedisConfig.class})
@DirtiesContext
class RuntimeRoutesHttpTest {
    @TempDir static Path dir;
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;
    @MockitoBean MediaPlayService media;
    @MockitoBean LabMediaPushService push;
    @MockitoBean LabSipClient sip;

    @Autowired ApplicationEventPublisher events;
    @Autowired LabChannelHolder channels;
    private RuntimeHttp http;
    private JSONObject contract;
    private String admin, member, outsider;

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + dir.resolve("routes.db") + "?busy_timeout=10000&transaction_mode=IMMEDIATE");
        properties.add("user.home", () -> dir.toString());
    }

    @Test
    void enabledRoutes() throws Exception {
        Path report = Path.of("target/runtime-routes-v1.json");
        Files.deleteIfExists(report);
        try (var input = new ClassPathResource("runtime-routes-v1.json").getInputStream()) {
            contract = JSON.parseObject(input);
        }
        assertEquals("runtime-routes-v1", contract.getString("version"));
        Set<String> registered = new TreeSet<>();
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            for (var method : mapping.getMethodsCondition().getMethods()) {
                for (String path : mapping.getPatternValues()) {
                    registered.add(method + " " + path);
                }
            }
        });
        var expected = contract.getJSONObject("routes").keySet();
        assertEquals(34, expected.size());
        for (var route : expected) assertTrue(registered.contains(route), route);
        http = new RuntimeHttp(port, contract.getJSONObject("routes"));
        String database = jdbc.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(dir.resolve("routes.db"), Path.of(database)));
        admin = login(1, "admin");
        member = login(2, "member");
        outsider = login(3, "outsider");
        keepalive();
        lab();
        tianyan("/api/tianyan/v1", "task", "DRIVING");
        tianyan("/tianyan/v1", "otherTask", "WALKING");
        http.verifyAndReport(report, contract.getString("version"));
    }

    private String login(int id, String name) throws IOException {
        String password = UUID.randomUUID().toString();
        if (id == 1) {
            assertEquals(1, jdbc.update("UPDATE tb_user SET password=? WHERE id=1 AND username='admin'",
                PasswordUtils.encode(password)));
        } else {
            jdbc.update("INSERT INTO tb_user(id,username,password) VALUES(?,?,?)", id, name, PasswordUtils.encode(password));
        }
        var result = http.json("POST", "/auth/login", null, JSONObject.of("username", name, "password", password),
            null, 200, 0);
        assertFalse(result.getString("accessToken").isBlank());
        return result.getString("accessToken");
    }

    private void keepalive() throws IOException {
        String path = "/index/hook/on_stock_server_keepalive";
        String node = contract.getString("stockId");
        jdbc.update("INSERT INTO tb_media_node(server_id,host,secret) VALUES(?,?,?)", node,
            "http://127.0.0.1:18082", UUID.randomUUID().toString());
        var event = JSONObject.of("mediaServerId", "unknown", "data", new JSONObject());
        http.json("POST", path, null, event, null, 403, -1);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_media_node WHERE status=1 OR keepalive>0", Integer.class));
        event.put("mediaServerId", node);
        long before = System.currentTimeMillis();
        http.json("POST", path, null, event, null, 200, 0);
        var updated = jdbc.queryForMap("SELECT status,keepalive FROM tb_media_node WHERE server_id=?", node);
        assertEquals(1, updated.get("status"));
        assertTrue(((Number) updated.get("keepalive")).longValue() >= before);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_media_node", Integer.class));
    }

    private void tianyan(String prefix, String taskKey, String mode) throws Exception {
        String region = contract.getString("regionCode");
        String version = http.get(prefix + "/capabilities", admin).getString("regionVersion");
        assertNotNull(version);
        String regions = prefix + "/regions";
        http.json("GET", regions, null, null, null, 401, "AUTHENTICATION_REQUIRED");
        http.json("GET", regions, outsider, null, null, 404, "NOT_FOUND");
        http.json("GET", regions + "?version=stale", admin, null, null, 409, "REGION_VERSION_CHANGED");
        String children = regions + "?parentCode=440000&limit=1";
        var directory = http.get(children, admin);
        assertEquals(region, directory.getJSONArray("items").getJSONObject(0).getString("code"));
        assertNotNull(directory.getString("nextCursor"));
        var next = http.get(children + "&cursor=" + directory.getString("nextCursor"), admin);
        assertNotEquals(region, next.getJSONArray("items").getJSONObject(0).getString("code"));
        var lookup = http.get(regions + "/lookup?q=" + region + "&source=offline", admin);
        assertEquals(version, lookup.getString("regionVersion"));
        assertEquals("offline", lookup.getString("source"));
        assertEquals("NOT_REQUESTED", lookup.getString("providerStatus"));
        assertEquals(region, lookup.getJSONArray("items").getJSONObject(0).getString("code"));
        var neighbors = http.get(regions + "/" + region + "/neighbors", admin);
        assertEquals(contract.getString("neighborCode"), neighbors.getJSONArray("items").getJSONObject(0).getString("code"));
        http.json("GET", regions + "/999999/neighbors", admin, null, null, 404, "NOT_FOUND");

        String filter = "?regionCode=" + region;
        var rows = http.get(prefix + "/events" + filter, admin).getJSONArray("items");
        assertEquals(3, rows.size());
        assertEquals(Set.of("A", "B", "C"), rows.toJavaList(JSONObject.class).stream()
            .map(row -> row.getString("cameraId")).collect(java.util.stream.Collectors.toSet()));
        assertTrue(http.get(prefix + "/events?q=absent", admin).getJSONArray("items").isEmpty());
        var groups = http.get(prefix + "/event-aggregates" + filter, admin);
        assertNotNull(Instant.parse(groups.getString("asOf")));
        var bucket = groups.getJSONArray("items").getJSONObject(0);
        assertEquals(region, bucket.getString("regionCode"));
        assertEquals(rows.size(), bucket.getIntValue("count"));
        var recent = http.get(prefix + "/recent-evidence" + filter, admin).getJSONArray("items");
        assertEquals(rows, recent);

        runTask(prefix, taskKey, mode, region, version);
    }

    private void runTask(String prefix, String taskKey, String mode, String region, String version) throws Exception {
        var task = new JSONObject(contract.getJSONObject(taskKey));
        task.put("regionCode", region);
        task.put("regionVersion", version);
        String tasks = prefix + "/tasks";
        http.json("POST", tasks, admin, task, null, 400, "INVALID_REQUEST");
        var created = http.json("POST", tasks, admin, task, taskKey, 201, 0);
        String id = created.getString("taskId");
        assertTrue(id.matches("[0-9a-f]{32}"));
        assertEquals(id, http.json("POST", tasks, admin, task, taskKey, 201, 0).getString("taskId"));
        var changed = new JSONObject(task);
        changed.putAll(contract.getJSONObject("task".equals(taskKey) ? "otherTask" : "task"));
        http.json("POST", tasks, admin, changed, taskKey, 409, "IDEMPOTENCY_MISMATCH");
        String detail = tasks + "/" + id;
        assertTrue(http.get(tasks, admin).getJSONArray("items").toJavaList(JSONObject.class)
            .stream().anyMatch(entry -> id.equals(entry.getString("taskId"))));
        http.json("GET", detail, member, null, null, 404, "NOT_FOUND");
        assertTrue(http.get(tasks, member).getJSONArray("items").isEmpty());
        http.json("GET", detail + "/observations", member, null, null, 404, "NOT_FOUND");
        String observations = detail + "/observations";
        var hits = awaitHits(observations);
        var first = hits.getJSONObject(0);
        assertEquals(id, first.getString("taskId"));
        assertEquals("HIT", first.getString("kind"));
        assertNotEquals(first.getString("cameraId"), hits.getJSONObject(1).getString("cameraId"));
        String firstId = first.getString("observationId");
        String secondId = hits.getJSONObject(1).getString("observationId");
        http.json("GET", prefix + "/feed", null, null, null, 401, "AUTHENTICATION_REQUIRED");
        http.replay(prefix + "/feed?taskId=" + id + "&after=" + created.getString("snapshotCursor"), admin, id, firstId);

        String open = prefix + "/evidence/" + first.getString("evidenceId") + ":open";
        var image = JSONObject.of("kind", "IMAGE");
        http.json("POST", open, member, image, null, 404, "NOT_FOUND");
        var grant = http.json("POST", open, admin, image, null, 200, 0);
        assertEquals("READY", grant.getString("openStatus"));
        assertTrue(Instant.parse(grant.getString("expiresAt")).isAfter(Instant.now()));
        String mediaUrl = grant.getString("mediaUrl");
        assertTrue(mediaUrl.matches("/api/tianyan/v1/media/[a-f0-9]{64}"));
        var bytes = http.binary(prefix + mediaUrl.substring("/api/tianyan/v1".length()), null, "image/png");
        assertNotNull(ImageIO.read(new ByteArrayInputStream(bytes)));
        http.json("GET", prefix + "/media/invalid", null, null, null, 404, "NOT_FOUND");

        String resolve = detail + "/reference-routes:resolve";
        var pair = JSONObject.of("fromObservationId", firstId, "toObservationId", secondId);
        var route = http.json("POST", resolve, admin, pair, null, 200, 0);
        assertEquals(mode, route.getString("mode"));
        assertEquals(Boolean.TRUE, route.get("referenceOnly"));
        assertEquals("UNAVAILABLE", route.getString("status"));
        assertEquals("PROVIDER_DISABLED", route.getString("reason"));
        assertFalse(route.containsKey("path"));
        pair.put("toObservationId", firstId);
        http.json("POST", resolve, admin, pair, null, 400, "INVALID_REQUEST");

        http.json("POST", detail + ":stop", member, null, "deny", 404, "NOT_FOUND");
        var stop = http.json("POST", detail + ":stop", admin, null, "stop", 202, 0);
        assertEquals("STOPPING", stop.getString("state"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        do {
            var state = http.get(detail, admin);
            if ("STOPPED".equals(state.getString("state"))) {
                assertEquals("DONE", state.getString("cleanupState"));
                assertTrue(http.get(observations, admin).getJSONArray("items").size() >= 2);
                return;
            }
            Thread.sleep(400);
        } while (System.nanoTime() < deadline);
        fail("Task did not stop");
    }

    private JSONArray awaitHits(String observations) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            JSONArray hits = new JSONArray();
            Set<String> cameras = new TreeSet<>();
            for (var row : http.get(observations, admin).getJSONArray("items").toJavaList(JSONObject.class)) {
                if ("HIT".equals(row.getString("kind")) && cameras.add(row.getString("cameraId"))) hits.add(row);
            }
            if (hits.size() >= 2) return hits;
            Thread.sleep(500);
        } while (System.nanoTime() < deadline);
        return fail("Expected two synthetic observations");
    }

    private void lab() throws Exception {
        String base = "/api/v1/lab/client/platform";
        String timeline = base + "/timeline", command = base + "/command", flv = base + "/media.flv";
        String device = contract.getString("deviceId");
        var play = JSONObject.of("action", "PLAY");
        http.json("GET", timeline, null, null, null, 403, 403);
        http.json("GET", timeline, member, null, null, 403, 403);
        http.json("POST", command, member, play, null, 403, 403);
        http.json("GET", flv, member, null, null, 403, 403);
        http.json("GET", timeline + "?after=-1", admin, null, null, 400, 400);
        http.json("GET", flv, admin, null, null, 404, 404);
        http.json("POST", command, admin, JSONObject.of("action", "PLAY", "deviceId", "other"), null, 400, 400);
        http.json("POST", command, admin, JSONObject.of("action", "UNKNOWN"), null, 400, 400);
        long seq = http.get(timeline, admin).getLongValue("nextAfter");
        events.publishEvent(new SseRelayEvent("device.catalog", Map.of("deviceId", "other", "count", 7)));
        events.publishEvent(new SseRelayEvent("device.catalog", Map.of("deviceId", device, "count", 4, "extra", "redact")));
        var page = http.get(timeline + "?after=" + seq, admin);
        assertEquals(seq + 1, page.getLongValue("nextAfter"));
        assertEquals(1, page.getJSONArray("items").size());
        var event = page.getJSONArray("items").getJSONObject(0);
        assertEquals("device.catalog", event.getString("topic"));
        assertEquals("DEVICE_TO_PLATFORM", event.getString("direction"));
        assertEquals(Map.of("count", 4), event.getJSONObject("fields"));
        assertTrue(http.get(timeline + "?after=99999999", admin).getBooleanValue("reset"));

        String channel = channels.channelIdOf(device, 1);
        String stream = "gb_live_" + device + "_" + channel;
        var live = new LivePlayDTO();
        live.setStreamId(stream);
        when(media.startLive(argThat(dto -> device.equals(dto.getDeviceId()) && channel.equals(dto.getChannelId()))))
            .thenReturn(live);
        // The sidecar's upstream is fixed. Bind only loopback and fail before PLAY if this port isn't ours.
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 18082), 0);
        byte[] fixture = {'F', 'L', 'V', 1, 1, 0, 0, 0, 9, 0, 0, 0, 0};
        upstream.createContext("/rtp/" + stream + ".live.flv", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, fixture.length);
                exchange.getResponseBody().write(fixture);
            }
        });
        upstream.start();
        try {
            assertTrue(http.json("POST", command, admin, play, null, 202, 0).getBoolean("accepted"));
            assertArrayEquals(fixture, http.binary(flv, admin, "video/x-flv"));
            verify(media).keepAlive(stream);
            var stop = JSONObject.of("action", "STOP");
            assertTrue(http.json("POST", command, admin, stop, null, 202, 0).getBoolean("accepted"));
            verify(media).closeStream(stream);
            verify(push).stop();
        } finally {
            upstream.stop(0);
        }
        http.json("GET", flv, admin, null, null, 404, 404);
        String settings = "/business-settings/protocol-lab";
        http.json("PUT", settings, admin, JSONObject.of("enabled", false), null, 200, 0);
        http.json("GET", timeline, admin, null, null, 403, 403);
        http.json("GET", flv, admin, null, null, 403, 403);
        http.json("POST", command, admin, play, null, 403, 403);
        http.json("PUT", settings, admin, JSONObject.of("enabled", true), null, 200, 0);
        assertTrue(http.get(timeline, admin).getJSONArray("items").isEmpty());
    }
}
