package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.luna.common.dto.ResultDTOUtils;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.voglander.client.service.device.Gb28181DeviceCommandService;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabChannelHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.tianyan.TianyanDemoLifecycle;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Explicit private-contract suite. No target URL or credentials are accepted from callers. */
@SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "voglander.protocol-lab.enabled=true", "voglander.protocol-lab.managed-local=true",
        "voglander.task.enabled=true", "voglander.task.runtime-enabled=true",
        "voglander.tianyan.enabled=true", "voglander.tianyan.actor-ids=1,2", "voglander.tianyan.reconcile-ms=3600000",
        "voglander.tianyan.region-catalog-seed-enabled=false", "voglander.tianyan.fixed-fixture-enabled=false", "voglander.tianyan.sample-period-seconds=2",
        "voglander.tianyan.amap-web-service-key=", "voglander.tianyan.amap-web-service-key-file="
    })
class ApifoxBusinessIT extends PairedHttpSupport {
    private static final String ROLE = "pair:role:";
    private static final String LOGIN = "pair:login:";
    private static final String SKY = "pair:tianyan:";
    private static final String LAB = "pair:gb:";
    private static final String LIST = "/system/role/list?name=" + URLEncoder.encode("巡检", StandardCharsets.UTF_8)
        + "&pageNum=1&pageSize=10";
    private static final String ROLE_ROOT = "/system/role";
    private static final String LAB_ROOT = "/api/v1/lab/client/platform";
    @Autowired ApplicationEventPublisher events;
    @Autowired VoglanderSipClientProperties client;
    @MockitoBean Gb28181DeviceCommandService commands;
    @MockitoBean LabMediaPushService push;
    @MockitoBean LabSipClient sip;
    @MockitoSpyBean TianyanStore tianyan;
    @Autowired TianyanDemoLifecycle lifecycle;
    @Autowired LabChannelHolder channels;
    @MockitoBean MediaPlayService media;

    @Test
    void unknownAccount() throws Exception {
        var body = http.conditions(LOGIN + "unknown", "username", "password");
        assertEquals(0, count("SELECT COUNT(*) FROM tb_user WHERE username=?", body.get("username")));
        http.exact(LOGIN + "unknown", "POST", "/auth/login", null, body);
    }

    @Test
    void invalidPassword() throws Exception {
        var body = http.conditions(LOGIN + "invalid", "username", "password");
        assertEquals("admin", body.get("username"));
        http.exact(LOGIN + "invalid", "POST", "/auth/login", null, body);
    }

    @Test
    void disabledAccount() throws Exception {
        var body = http.conditions(LOGIN + "disabled", "username", "password");
        String account = body.getString("username");
        assertEquals(1, jdbc.update("INSERT INTO tb_user(username,password,status) VALUES(?,?,0)",
            account, PasswordUtils.encode(body.getString("password"))));
        try {
            http.exact(LOGIN + "disabled", "POST", "/auth/login", null, body);
        } finally {
            assertEquals(1, jdbc.update("DELETE FROM tb_user WHERE username=? AND status=0", account));
        }
    }

    @Test
    void logoutInvalidatesOnlyItsOwnRefreshChain() throws Exception {
        String key = "preview:468952855";
        var refresh = http.json(key, "POST", "/auth/refresh", admin, null).getJSONObject("data");
        assertEquals(http.expected(key).getJSONObject("data").get("status"), refresh.get("status"));
        String refreshed = refresh.getString("data");
        assertTrue(refreshed != null && !refreshed.isBlank() && !refreshed.equals(admin));
        String separate = login("admin", adminPassword);
        assertNotEquals(0, separate.length());
        assertTrue(!separate.equals(admin) && !separate.equals(refreshed));
        http.exact("preview:468952854", "POST", "/auth/logout", refreshed, null);
        http.exact("preview:468952854", "POST", "/auth/logout", refreshed, null);
        for (String token : List.of(admin, refreshed)) {
            http.exact(LOGIN + "expired", "GET", "/user/info", token, null);
            http.exact(LOGIN + "revoked", "POST", "/auth/refresh", token, null);
        }
        var current = http.json("sample:468952820", "GET", "/user/info", separate, null);
        assertEquals("admin", current.getJSONObject("data").getString("username"));
        http.exact("preview:468952854", "POST", "/auth/logout", separate, null);
    }

    @Test
    void roleLifecycle() throws Exception {
        var menu = http.expected(ROLE + "menus").getJSONArray("data");
        for (Object node : menu) seedMenu((JSONObject) node);
        try {
            var tree = http.json(ROLE + "menus", "GET", "/system/menu/list", admin, null).getJSONArray("data");
            checkMenu(menu, tree);
            var system = rolePage("empty", List.of(), null);
            long id = createRole();
            String resource = ROLE_ROOT + "/" + id;
            try {
                var initial = state(id, "list", "detail");
                rolePage("list", system, initial);
                var invalid = http.cases.roleWrite(21, ROLE + "invalid");
                http.exact(ROLE + "invalid", "PUT", resource, admin, invalid);
                assertEquals(initial, state(id, "list", "detail"), "Rejected update changed the role");
                for (var step : List.of(List.of("disabled", "afterDisable"), List.of("list", "detail"),
                    List.of("renamed", "afterRename"), List.of("added", "afterAdd"),
                    List.of("replaced", "afterReplace"), List.of("cleared", "afterClear"))) {
                    http.exact(ROLE + "updated", "PUT", resource, admin, writable(step.get(1)));
                    var actual = state(id, step.get(0), step.get(1));
                    assertEquals(initial.get("createTime"), actual.get("createTime"));
                    rolePage(step.get(0), system, actual);
                }
                var rename = http.cases.body(ROLE + "updated");
                assertTrue(rename.getJSONArray("permissions").isEmpty());
                http.exact(ROLE + "updated", "PUT", resource, admin, rename);
                var renamed = http.json(ROLE + "emptyRenamed", "GET", LIST, admin, null)
                    .getJSONObject("data").getJSONArray("items").getJSONObject(0);
                assertEquals(id, renamed.getLongValue("id"));
                assertEquals(initial.get("createTime"), renamed.get("createTime"));
                assertEquals(0, count("SELECT COUNT(*) FROM tb_role_menu WHERE role_id=?", id));
                rolePage("emptyRenamed", system, renamed);
                http.exact(ROLE + "deleted", "DELETE", resource, admin, null);
                emptyRolePage();
                http.exact(ROLE + "missing", "GET", resource, admin, null);
                rolePage("empty", system, null);
                assertEquals(0, count("SELECT COUNT(*) FROM tb_role_menu WHERE role_id=?", id));
            } finally {
                cleanupRole(id);
            }
        } finally {
            for (Object node : menu) removeMenu((JSONObject) node);
        }
    }

    private List<JSONObject> rolePage(String state, List<JSONObject> system, JSONObject synthetic) throws Exception {
        var key = ROLE + state;
        var reply = http.send(key, "GET", http.cases.path(key), admin, null, null);
        var data = http.envelope(reply).getJSONObject("data");
        var expected = http.expected(key).getJSONObject("data");
        assertEquals(Set.of("items", "total"), data.keySet());
        var rows = data.getJSONArray("items").toJavaList(JSONObject.class);
        assertEquals(rows.size(), data.get("total"));
        var fixture = expected.getJSONArray("items");
        // The unfiltered client page also includes both roles seeded by the real SQLite initializer.
        assertEquals(2 + fixture.size(), rows.size());
        reply.trace().put("check", "synthetic-role-projection");
        reply.trace().put("actualRows", rows.size());
        reply.trace().put("expectedSyntheticRows", fixture.size());
        reply.trace().put("totalPresent", data.containsKey("total"));
        if (system.isEmpty()) {
            assertNull(synthetic);
            assertEquals(Set.of("系统管理员", "普通用户"), Set.copyOf(rows.stream().map(r -> r.getString("name")).toList()));
            return rows;
        }
        assertTrue(rows.containsAll(system), "Pre-existing role rows must not change");
        if (synthetic != null) {
            assertEquals(1, fixture.size());
            assertTrue(rows.contains(synthetic), "The unfiltered and filtered role reads must agree");
            var reference = fixture.getJSONObject(0);
            assertEquals(reference.keySet(), synthetic.keySet());
            for (String field : List.of("name", "status", "remark", "permissions")) {
                assertEquals(reference.get(field), synthetic.get(field), field);
            }
            assertInstanceOf(Long.class, synthetic.get("updateTime"));
        }
        return rows;
    }

    private void seedMenu(JSONObject row) {
        // The empty test database comes with a seeded About entry at the synthetic catalog's ID.
        if (row.getIntValue("id") == 10) {
            assertEquals(1, jdbc.update("UPDATE tb_menu SET id=-10 WHERE id=10 AND menu_code='About'"));
            jdbc.update("UPDATE tb_role_menu SET menu_id=-10 WHERE menu_id=10");
        }
        assertEquals(1, jdbc.update("""
            INSERT INTO tb_menu(id,parent_id,menu_code,menu_name,menu_type,status,path,meta)
            VALUES(?,?,?,?,?,?,?,?)
            """, row.getIntValue("id"), row.getIntValue("pid"), row.getString("name"),
            row.getString("name"), "catalog".equals(row.getString("type")) ? 1 : 2,
            row.getIntValue("status"), row.getString("path"), row.getJSONObject("meta").toJSONString()));
        if (row.containsKey("children")) {
            for (Object child : row.getJSONArray("children")) seedMenu((JSONObject) child);
        }
    }

    private void removeMenu(JSONObject row) {
        if (row.containsKey("children")) {
            for (Object child : row.getJSONArray("children")) removeMenu((JSONObject) child);
        }
        assertEquals(1, jdbc.update("DELETE FROM tb_menu WHERE id=? AND menu_code=?", row.get("id"), row.get("name")));
        if (row.getIntValue("id") == 10) {
            assertEquals(1, jdbc.update("UPDATE tb_menu SET id=10 WHERE id=-10 AND menu_code='About'"));
            jdbc.update("UPDATE tb_role_menu SET menu_id=10 WHERE menu_id=-10");
        }
    }

    private static void checkMenu(JSONArray expected, JSONArray actual) {
        for (var row : expected.toJavaList(JSONObject.class)) {
            var found = actual.toJavaList(JSONObject.class).stream()
                .filter(node -> row.get("id").equals(node.get("id"))).toList();
            assertEquals(1, found.size(), "Each seeded menu must occur exactly once");
            var node = found.get(0);
            for (String field : List.of("pid", "name", "path", "type", "status")) {
                assertEquals(row.get(field), node.get(field), field);
            }
            assertEquals(row.getJSONObject("meta").get("title"), node.getJSONObject("meta").get("title"));
            if (row.containsKey("children")) checkMenu(row.getJSONArray("children"), node.getJSONArray("children"));
        }
    }

    private JSONObject writable(String key) {
        var source = http.expected(ROLE + key).getJSONObject("data");
        int number = Map.of("afterDisable", 6, "detail", 9, "afterRename", 12,
            "afterAdd", 15, "afterReplace", 18, "afterClear", 24).get(key);
        var body = http.cases.roleWrite(number, ROLE + "updated");
        assertEquals(Set.of("name", "status", "remark", "permissions"), body.keySet());
        for (String field : body.keySet()) assertEquals(source.get(field), body.get(field), field);
        return body;
    }

    private void emptyRolePage() throws Exception {
        var key = ROLE + "empty";
        var actual = http.json(key, "GET", LIST, admin, null);
        var expected = http.expected(key);
        assertEquals(expected.keySet(), actual.keySet());
        var page = actual.getJSONObject("data");
        assertEquals(Set.of("items", "total"), page.keySet());
        assertEquals(0, page.get("total")); // #297 adds the exact filtered count to the frozen v2 projection.
        assertEquals(expected.getJSONObject("data").get("items"), page.get("items"));
        assertTrue(page.getJSONArray("items").isEmpty());
    }

    private long createRole() throws Exception {
        emptyRolePage();
        var creation = http.cases.roleWrite(3, ROLE + "created");
        assertEquals(writable("detail"), creation);
        http.exact(ROLE + "created", "POST", ROLE_ROOT, admin, creation);
        var result = http.json(ROLE + "list", "GET", LIST, admin, null).getJSONObject("data");
        assertEquals(1, result.get("total"));
        assertEquals(1, result.getJSONArray("items").size());
        var id = result.getJSONArray("items").getJSONObject(0).get("id");
        assertTrue(id instanceof Integer || id instanceof Long);
        long value = ((Number) id).longValue();
        http.cases.bindRole(http.expected(ROLE + "detail").getJSONObject("data").getLongValue("id"), value);
        return value;
    }

    private JSONObject state(long id, String list, String detail) throws Exception {
        var result = http.json(ROLE + list, "GET", LIST, admin, null).getJSONObject("data");
        assertEquals(Set.of("items", "total"), result.keySet());
        assertEquals(1, result.get("total"));
        var items = result.getJSONArray("items");
        assertEquals(1, items.size());
        var actual = http.json(ROLE + detail, "GET", ROLE_ROOT + "/" + id, admin, null).getJSONObject("data");
        assertEquals(actual, items.getJSONObject(0));
        var row = http.expected(ROLE + list).getJSONObject("data").getJSONArray("items").getJSONObject(0);
        assertEquals(row, http.expected(ROLE + detail).getJSONObject("data"));
        assertEquals(row.keySet(), actual.keySet());
        assertTrue(actual.get("id") instanceof Integer || actual.get("id") instanceof Long);
        assertEquals(id, actual.getLongValue("id"));
        for (String field : List.of("name", "status", "remark")) assertEquals(row.get(field), actual.get(field), field);
        for (String field : List.of("createTime", "updateTime")) {
            assertInstanceOf(Long.class, actual.get(field));
            assertTrue(Math.abs(actual.getLongValue(field) - System.currentTimeMillis()) < 120_000, field);
        }
        var expected = row.getJSONArray("permissions");
        var granted = actual.getJSONArray("permissions");
        assertEquals(expected.size(), granted.size());
        assertEquals(Set.copyOf(expected), Set.copyOf(granted));
        assertTrue(actual.getLongValue("updateTime") >= actual.getLongValue("createTime"));
        assertEquals(expected.toJavaList(Long.class).stream().sorted().toList(),
            jdbc.queryForList("SELECT menu_id FROM tb_role_menu WHERE role_id=? ORDER BY menu_id", Long.class, id));
        assertEquals(granted.size(), count("SELECT COUNT(*) FROM tb_role_menu WHERE role_id=?", id));
        return actual;
    }

    private void cleanupRole(long id) {
        jdbc.update("DELETE FROM tb_role_menu WHERE role_id=?", id);
        jdbc.update("DELETE FROM tb_role WHERE id=?", id);
    }

    @Test
    void anonymousRoleWriteDenied() throws Exception {
        deniedRoleUpdate(null, "unauthorized");
    }

    @Test
    void memberRoleWriteDenied() throws Exception {
        deniedRoleUpdate(member, "forbidden");
    }

    private void deniedRoleUpdate(String bearer, String key) throws Exception {
        var menus = http.expected(ROLE + "menus").getJSONArray("data").getJSONObject(0);
        seedMenu(menus);
        try {
            long id = createRole();
            try {
                var before = state(id, "list", "detail");
                var role = jdbc.queryForList("SELECT * FROM tb_role WHERE id=?", id);
                var grants = jdbc.queryForList("SELECT * FROM tb_role_menu WHERE role_id=? ORDER BY id", id);
                var result = http.send(ROLE + key, "PUT", ROLE_ROOT + "/" + id, bearer, writable("afterAdd"), null);
                var recorded = jdbc.queryForList("SELECT menu_id FROM tb_role_menu WHERE role_id=? ORDER BY menu_id",
                    Long.class, id);
                http.measure("permissionRowsBeforeAttempt", before.getJSONArray("permissions").size());
                http.measure("permissionRowsAfterAttempt", recorded.size());
                http.measure("unchangedRoleNames", count("SELECT COUNT(*) FROM tb_role WHERE id=? AND role_name=?",
                    id, before.get("name")));
                assertAll(() -> http.matches(result),
                    () -> assertEquals(role, jdbc.queryForList("SELECT * FROM tb_role WHERE id=?", id)),
                    () -> assertEquals(grants, jdbc.queryForList("SELECT * FROM tb_role_menu WHERE role_id=? ORDER BY id", id)),
                    () -> assertEquals(before.getJSONArray("permissions").toJavaList(Long.class), recorded),
                    () -> assertEquals(before, state(id, "list", "detail")));
            } finally {
                cleanupRole(id);
            }
        } finally {
            removeMenu(menus);
        }
    }

    @Test
    void failedProtocolLabSaveLeavesOriginalValue() throws Exception {
        var path = "/business-settings/protocol-lab";
        var key = "page:BusinessSettings:labOn";
        var original = http.json(key, "GET", path, admin, null);
        assertEquals(http.expected(key).get("data"), original.get("data"));
        String query = "SELECT COUNT(*) FROM tb_business_setting_kv WHERE setting_key='protocolLabEnabled'";
        assertEquals(0, count(query));
        jdbc.execute("""
            CREATE TRIGGER isolated_lab_write BEFORE INSERT ON tb_business_setting_kv
            WHEN NEW.setting_key='protocolLabEnabled'
            BEGIN SELECT RAISE(ABORT,'synthetic write error'); END
            """);
        try {
            var request = Map.of("enabled", false);
            var failed = http.send("page:BusinessSettings:labFailure", "PUT", path, admin, request, null);
            http.matches(failed);
            assertEquals(true, failed.trace().get("noStore"));
            assertEquals(0, count(query));
        } finally {
            jdbc.execute("DROP TRIGGER isolated_lab_write");
        }
        assertEquals(original, http.json(key, "GET", path, admin, null));
    }

    @Test
    void damagedOnvifSettingIsNotSilentlyReplaced() throws Exception {
        String path = "/business-settings/onvif-network";
        String key = "component:OnvifNetworkSettings:";
        http.exact(key + "defaults", "GET", path, admin, null);
        assertEquals(1, jdbc.update("""
            INSERT INTO tb_onvif_network_setting(id,allowed_subnets,discovery_enabled,revision,updated_epoch_ms)
            VALUES(1,'invalid',0,1,1)
            """));
        try {
            var failed = http.send(key + "readFailed", "GET", path, admin, null, null);
            http.matches(failed);
            assertEquals(true, failed.trace().get("noStore"));
            assertEquals(1, count("""
                SELECT COUNT(*) FROM tb_onvif_network_setting WHERE id=1 AND allowed_subnets='invalid'
                AND discovery_enabled=0 AND revision=1 AND updated_epoch_ms=1
                """));
        } finally {
            jdbc.update("DELETE FROM tb_onvif_network_setting WHERE id=1");
        }
        http.exact(key + "defaults", "GET", path, admin, null);
    }

    @Test
    void labPlaybackRejectsConcurrentAndInactiveReaders() throws Exception {
        var path = LAB_ROOT + "/media.flv";
        var command = LAB_ROOT + "/command";
        var source = "sample:547581539";
        var bytes = http.binary(source, "video/x-flv");
        var device = client.getClientId();
        var channel = channels.channelIdOf(device, 1);
        var stream = "gb_live_" + device + "_" + channel;
        var live = new LivePlayDTO();
        live.setStreamId(stream);
        when(media.startLive(argThat(dto -> device.equals(dto.getDeviceId()) && channel.equals(dto.getChannelId()))))
            .thenReturn(live);
        http.exact(LAB + "noPlayback", "GET", path, admin, null);
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 18082), 1);
        upstream.createContext("/rtp/" + stream + ".live.flv", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, bytes.length);
                reading.countDown();
                if (release.await(3, TimeUnit.SECONDS)) exchange.getResponseBody().write(bytes);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        upstream.start();
        try {
            http.exact("preview:547579764", "POST", command, admin, Map.of("action", "PLAY"));
            var first = new FutureTask<>(() -> http.send(source, "GET", path, admin, null, null));
            new Thread(first, "isolated-flv-reader").start();
            try {
                assertTrue(reading.await(5, TimeUnit.SECONDS));
                http.exact(LAB + "busy", "GET", path, admin, null);
            } finally {
                release.countDown();
            }
            http.checkBytes(first.get(5, TimeUnit.SECONDS), "video/x-flv", bytes);
            verify(media).keepAlive(stream);
            http.exact("preview:547579764", "POST", command, admin, Map.of("action", "STOP"));
            verify(media).closeStream(stream);
            verify(push).stop();
        } finally {
            upstream.stop(0);
        }
        http.exact(LAB + "noPlayback", "GET", path, admin, null);
    }

    @Test
    void labClientRegisterAndAdvertiseChannels() throws Exception {
        String clientRoot = "/api/v1/lab/client";
        var original = channels.current();
        var register = http.cases.body(LAB + "registered");
        var catalog = http.cases.body("preview:469366479");
        var expires = register.getIntValue("expires");
        var count = catalog.getIntValue("channelCount");
        var name = catalog.getString("catalogName");
        assertEquals(1800, expires);
        assertEquals(3, count);
        assertEquals("内置模拟通道", name);
        try {
            http.exact(LAB + "registered", "POST", clientRoot + "/register", admin, register);
            verify(sip).register(expires);
            http.exact("preview:469366479", "POST", clientRoot + "/catalog/push", admin, catalog);
            verify(sip).pushCatalog(count, name);
            assertEquals(count, channels.current().getCount());
            assertEquals(name, channels.current().getNamePrefix());
            http.measure("configuredChannels", count);
            http.measure("registrationSeconds", expires);
        } finally {
            channels.update(original.getCount(), original.getNamePrefix());
        }
    }

    @Test
    void labCommandAndTimeline() throws Exception {
        String command = LAB_ROOT + "/command";
        String timeline = LAB_ROOT + "/timeline";
        String device = client.getClientId();
        var request = http.cases.body(LAB + "reject");
        assertEquals("CATALOG", request.get("action"));
        when(commands.queryCatalog(device)).thenReturn(null).thenReturn(ResultDTOUtils.success(null));
        http.exact(LAB + "reject", "POST", command, admin, request);
        http.exact("preview:547579764", "POST", command, admin, request);
        verify(commands, times(2)).queryCatalog(device);
        http.exact(LAB + "reset", "GET", timeline + "?after=1", admin, null);
        events.publishEvent(new SseRelayEvent("device.register", Map.of("deviceId", "other", "status", 200)));
        events.publishEvent(new SseRelayEvent("device.register", Map.of("deviceId", device, "status", 200, "extra", "omit")));
        var row = http.json(LAB + "timeline", "GET", timeline + "?after=0", admin, null).getJSONObject("data");
        var expected = http.expected(LAB + "timeline").getJSONObject("data");
        assertEquals(expected.get("nextAfter"), row.get("nextAfter"));
        assertEquals(expected.get("reset"), row.get("reset"));
        assertEquals(1, row.getJSONArray("items").size());
        var entry = row.getJSONArray("items").getJSONObject(0);
        var reference = expected.getJSONArray("items").getJSONObject(0);
        assertEquals(reference.keySet(), entry.keySet());
        for (String field : List.of("seq", "topic", "direction", "fields")) assertEquals(reference.get(field), entry.get(field));
        assertInstanceOf(Long.class, entry.get("at"));
        assertTrue(Math.abs(System.currentTimeMillis() - entry.getLongValue("at")) < 10_000);
        http.exact(LAB + "next", "GET", timeline + "?after=" + row.get("nextAfter"), admin, null);
    }

    @Test
    void eventReadMayRetryAfterStorageFailure() throws Exception {
        String events = http.cases.path(SKY + "temporary");
        doThrow(new ServiceException("isolated event store unavailable")).doCallRealMethod().when(tianyan)
            .eventBatch(eq("1"), anyLong(), anyLong(), isNull(), anyLong(), anyString(), anyInt());
        failure(http.send(SKY + "temporary", "GET", events, admin, null, null));
        var recovered = http.json("preview:547579769", "GET", events, admin, null).getJSONObject("data");
        assertFalse(recovered.getJSONArray("items").isEmpty());
    }

    @Test
    void pluginPlannerUsesCollectionRegionDirectory() throws Exception {
        String path = "/api/v1/image-collection-tasks/regions";
        http.exact("pair:plugin:province", "GET", path, admin, null);
        var province = http.expected("pair:plugin:province").getJSONObject("data");
        String code = province.getJSONArray("items").getJSONObject(0).getString("code");
        var cityPath = path + "?parentCode=" + code + "&regionVersion=" + province.getString("regionVersion");
        http.exact("pair:plugin:regions", "GET", cityPath, admin, null);
        var candidates = http.expected("pair:plugin:regions").getJSONObject("data");
        var plan = http.cases.body("pair:plugin:created");
        assertEquals(plan.get("regionVersion"), candidates.get("regionVersion"));
        assertTrue(candidates.getJSONArray("items").toJavaList(JSONObject.class).stream()
            .anyMatch(row -> row.get("code").equals(plan.get("regionCode"))));
    }

    @Test
    void emptyEventsAndRegionHierarchy() throws Exception {
        var prefix = "/tianyan/v1";
        http.exact(SKY + "province", "GET", http.cases.path(SKY + "province"), admin, null);
        var province = http.expected(SKY + "province").getJSONObject("data").getJSONArray("items").getJSONObject(0);
        for (var variant : http.cases.variants(SKY + "regions")) {
            assertTrue(variant.path().endsWith("parentCode=" + province.get("code")));
            http.exact(SKY + "regions", "GET", variant.path(), admin, null);
        }
        var city = http.expected(SKY + "created").getJSONObject("data").getString("regionCode");
        http.exact(SKY + "neighbors", "GET", prefix + "/regions/" + city + "/neighbors?version=fixture-v1", admin, null);
        http.exact(SKY + "lookup", "GET", prefix + "/regions/lookup?q=" + city + "&regionVersion=fixture-v1&source=offline", admin, null);
        http.exact(SKY + "mapOff", "GET", prefix + "/map-config", admin, null);
        for (var key : List.of("eventsEmpty", "recentEmpty")) {
            for (var variant : http.cases.variants(SKY + key)) {
                http.exact(SKY + key, "GET", variant.path(), admin, null);
            }
        }
        for (var key : List.of("aggregatesEmpty", "cityAggregates")) {
            var binding = SKY + key;
            for (var variant : http.cases.variants(binding)) {
                var data = http.json(binding, "GET", variant.path(), admin, null).getJSONObject("data");
                var expected = http.expected(binding).getJSONObject("data");
                assertEquals(expected.keySet(), data.keySet());
                assertEquals(expected.get("items"), data.get("items"));
                assertNotNull(Instant.parse(data.getString("asOf")));
            }
        }
        var events = citySightings("cityEvents");
        assertEquals(events, citySightings("cityRecent"));
        for (var row : events.toJavaList(JSONObject.class)) {
            String camera = row.getString("cameraId");
            verifyEvidence(row, "cityOpen" + camera, camera.equals("A") ? "png" : "png" + camera, admin, "occurredAt");
        }
    }

    private JSONArray citySightings(String key) throws Exception {
        JSONArray rows = null;
        for (var variant : http.cases.variants(SKY + key)) {
            var current = citySightings(SKY + key, variant.path());
            if (rows == null) rows = current;
            else assertEquals(rows, current);
        }
        assertNotNull(rows);
        return rows;
    }

    private JSONArray citySightings(String binding, String path) throws Exception {
        var expected = http.expected(binding).getJSONObject("data");
        var data = http.json(binding, "GET", path, admin, null).getJSONObject("data");
        assertEquals(expected.keySet(), data.keySet());
        assertEquals(expected.get("nextCursor"), data.get("nextCursor"));
        var items = data.getJSONArray("items");
        assertEquals(expected.getJSONArray("items").size(), items.size());
        for (int index = 0; index < items.size(); index++) {
            var source = expected.getJSONArray("items").getJSONObject(index);
            var item = items.getJSONObject(index);
            assertEquals(source.keySet(), item.keySet());
            for (var field : List.of("regionCode", "cameraId", "cameraName", "kind", "title", "revision", "position")) {
                assertEquals(source.get(field), item.get(field), field);
            }
            for (var field : List.of("eventId", "evidenceId")) assertTrue(item.getString(field).matches("[0-9a-f]{32}"));
            http.cases.bind(source.getString("evidenceId"), item.getString("evidenceId"));
            var at = Instant.parse(item.getString("occurredAt"));
            assertFalse(Instant.parse(item.getString("receivedAt")).isBefore(at));
            if (index > 0) assertEquals(Instant.parse(items.getJSONObject(index - 1).getString("occurredAt")), at.plusSeconds(2));
        }
        return items;
    }

    @Test
    void realSyntheticObservationsConnectRouteAndImage() throws Exception {
        String base = "/tianyan/v1";
        var body = new JSONObject();
        var source = http.expected(SKY + "created").getJSONObject("data");
        for (var field : List.of("targetType", "targetRef", "regionCode", "regionVersion")) {
            body.put(field, source.get(field));
        }
        // The second synthetic owner keeps this sampling task independent of the admin's empty-state checks.
        var task = snapshot(http.send(SKY + "created", "POST", base + "/tasks", member, body,
            http.cases.header(SKY + "created", "Idempotency-Key")));
        String id = task.getString("taskId");
        String detail = base + "/tasks/" + id;
        lifecycle.reconcile();
        var events = observations(detail, id);
        var first = events.getJSONObject(1);
        var second = events.getJSONObject(0);
        var from = first.getString("observationId");
        var to = second.getString("observationId");
        var route = http.json(SKY + "route", "POST", detail + "/reference-routes:resolve", member,
            Map.of("fromObservationId", from, "toObservationId", to)).getJSONObject("data");
        var reference = http.expected(SKY + "route").getJSONObject("data");
        assertEquals(reference.keySet(), route.keySet());
        for (var key : List.of("mode", "status", "reason", "referenceOnly")) assertEquals(reference.get(key), route.get(key));
        assertEquals(shortDigest(id + ":" + reference.get("mode") + ":" + from + ":" + to), route.get("routeKey"));

        var current = http.json(SKY + "observedDetail", "GET", detail, member, null).getJSONObject("data");
        var observed = http.expected(SKY + "observedDetail").getJSONObject("data");
        assertEquals(observed.keySet(), current.keySet());
        assertEquals(id, current.get("taskId"));
        assertEquals(second, current.get("observedLatest"));
        assertEquals(Map.of("A", first, "B", second), current.get("lastEvidenceByCamera"));
        for (var key : List.of("state", "collectionHealth", "cleanupState", "revision")) {
            assertEquals(observed.get(key), current.get(key));
        }
        checkList(SKY + "observedList", base + "/tasks?limit=100", current, member);
        verifyEvidence(first, "open", "png", member, "observedAt");
        verifyEvidence(second, "openB", "pngB", member, "observedAt");
        http.replay("preview:547581519", member, id, from);
    }

    private void verifyEvidence(JSONObject hit, String openKey, String imageKey, String bearer, String timestamp)
        throws Exception {
        var open = "/tianyan/v1/evidence/" + hit.get("evidenceId") + ":open";
        var proof = http.json(SKY + openKey, "POST", open, bearer, Map.of("kind", "IMAGE")).getJSONObject("data");
        var expected = http.expected(SKY + openKey).getJSONObject("data");
        assertEquals(expected.keySet(), proof.keySet());
        for (var key : List.of("openStatus", "contentType")) assertEquals(expected.get(key), proof.get(key));
        for (var key : List.of("captureAt", "availableFrom", "availableTo")) assertEquals(hit.get(timestamp), proof.get(key));
        assertTrue(Instant.parse(proof.getString("expiresAt")).isAfter(Instant.now()));
        var media = proof.getString("mediaUrl");
        assertTrue(media.matches("/api/tianyan/v1/media/[a-f0-9]{64}"));
        http.cases.bind(expected.getString("mediaUrl").substring(expected.getString("mediaUrl").lastIndexOf('/') + 1),
            media.substring(media.lastIndexOf('/') + 1));
        var binary = http.send(SKY + imageKey, "GET", media.substring("/api".length()), null, null, null);
        http.checkBytes(binary, "image/png", http.binary(SKY + imageKey, "image/png"));
        assertEquals(true, binary.trace().get("noStore"));
    }

    private JSONArray observations(String detail, String id) throws Exception {
        var reference = http.expected(SKY + "observations").getJSONObject("data");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            var query = http.send(SKY + "observations", "GET", detail + "/observations?limit=100", member, null, null);
            var page = http.envelope(query).getJSONObject("data");
            assertEquals(reference.keySet(), page.keySet());
            assertEquals(reference.get("nextBefore"), page.get("nextBefore"));
            var hits = page.getJSONArray("items");
            if (hits.size() >= 2) {
                assertEquals(reference.getJSONArray("items").size(), hits.size());
                for (int index = 0; index < hits.size(); index++) {
                    var row = hits.getJSONObject(index);
                    var source = reference.getJSONArray("items").getJSONObject(index);
                    assertEquals(source.keySet(), row.keySet());
                    for (var key : List.of("revision", "kind", "cameraId", "cameraName", "position")) {
                        assertEquals(source.get(key), row.get(key), key);
                    }
                    assertEquals(id, row.get("taskId"));
                    var observation = source.getString("observationId").replace(source.getString("taskId"), id);
                    assertEquals(observation, row.get("observationId"));
                    assertEquals(shortDigest(observation), row.get("evidenceId"));
                    http.cases.bind(source.getString("evidenceId"), row.getString("evidenceId"));
                    assertEquals(Instant.parse(row.getString("observedAt")), Instant.parse(row.getString("receivedAt")));
                }
                assertTrue(Instant.parse(hits.getJSONObject(0).getString("observedAt"))
                    .isAfter(Instant.parse(hits.getJSONObject(1).getString("observedAt"))));
                query.trace().put("check", "ordered-observations");
                return hits;
            }
            query.trace().put("check", "await-sampling");
            Thread.sleep(300);
        } while (System.nanoTime() < deadline);
        return fail("Missing two synthetic hits from the candidate runtime");
    }

    private static String shortDigest(String value) throws Exception {
        var bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(bytes, 0, 16);
    }

    @Test
    void stoppedTianyanTaskIsIdempotent() throws Exception {
        String tasks = "/tianyan/v1/tasks";
        var capabilities = http.json(SKY + "caps", "GET", "/tianyan/v1/capabilities", admin, null)
            .getJSONObject("data");
        var expected = http.expected(SKY + "caps").getJSONObject("data");
        assertEquals(expected.keySet(), capabilities.keySet());
        for (var field : expected.keySet()) {
            if (!field.equals("serverTime")) assertEquals(expected.get(field), capabilities.get(field), field);
        }
        assertNotNull(Instant.parse(capabilities.getString("serverTime")));
        var source = http.expected(SKY + "created").getJSONObject("data");
        var body = new JSONObject();
        for (String key : List.of("targetType", "targetRef", "regionCode")) body.put(key, source.get(key));
        body.put("regionVersion", capabilities.get("regionVersion"));
        http.exact(SKY + "tasksEmpty", "GET", tasks + "?limit=100", admin, null);
        var created = snapshot(http.send(SKY + "created", "POST", tasks, admin, body,
            http.cases.header(SKY + "created", "Idempotency-Key")));
        String detail = tasks + "/" + created.getString("taskId");
        String stop = detail + ":stop";
        checkList(SKY + "createdList", tasks + "?limit=100", created, admin);
        var prior = snapshot(http.send(SKY + "createdDetail", "GET", detail, admin, null, null));
        assertEquals(created.get("taskId"), prior.get("taskId"));
        http.exact(SKY + "observationsEmpty", "GET", detail + "/observations?limit=100", admin, null);
        failure(http.send(SKY + "denied", "POST", stop, member, http.cases.body(SKY + "denied"),
            http.cases.header(SKY + "denied", "Idempotency-Key")));
        checkList(SKY + "createdList", tasks + "?limit=100", prior, admin);
        JSONObject stopping = null;
        for (var variant : http.cases.variants(SKY + "stopping")) {
            assertEquals(stop, variant.path());
            var current = snapshot(http.send(SKY + "stopping", "POST", stop, admin, variant.body(),
                variant.headers().get("Idempotency-Key")));
            if (stopping == null) stopping = current;
            else assertEquals(stopping.get("revision"), current.get("revision"));
        }
        assertNotNull(stopping);
        // Drive the unmodified scheduled method only after STARTING and STOPPING have been observed.
        lifecycle.reconcile();
        var stopped = snapshot(http.send(SKY + "detail", "GET", detail, admin, null, null));
        var replay = snapshot(http.send(SKY + "stopped", "POST", stop, admin, http.cases.body(SKY + "stopped"),
            http.cases.header(SKY + "stopped", "Idempotency-Key")));
        var read = snapshot(http.send(SKY + "detail", "GET", detail, admin, null, null));
        var updated = Instant.parse(created.getString("updatedAt"));
        for (var current : List.of(prior, stopping, stopped, replay, read)) {
            assertEquals(created.get("taskId"), current.get("taskId"));
            assertEquals(created.get("createdAt"), current.get("createdAt"));
            var at = Instant.parse(current.getString("updatedAt"));
            assertFalse(at.isBefore(updated));
            updated = at;
        }
        for (var field : List.of("state", "revision", "cleanupState", "updatedAt")) {
            assertEquals(stopped.get(field), replay.get(field), field);
            assertEquals(replay.get(field), read.get(field), field);
        }
        checkList(SKY + "stoppedList", tasks + "?limit=100", read, admin);
    }

    private void checkList(String key, String tasks, JSONObject detail, String bearer) throws Exception {
        var result = http.json(key, "GET", tasks, bearer, null).getJSONObject("data");
        var expected = http.expected(key).getJSONObject("data");
        assertEquals(expected.keySet(), result.keySet());
        assertEquals(expected.get("nextCursor"), result.get("nextCursor"));
        assertEquals(1, result.getJSONArray("items").size());
        var item = result.getJSONArray("items").getJSONObject(0);
        var row = expected.getJSONArray("items").getJSONObject(0);
        assertEquals(row.keySet(), item.keySet());
        for (var field : row.keySet()) {
            assertEquals(detail.get(field), item.get(field), field);
            if (!Set.of("taskId", "createdAt", "updatedAt").contains(field)) assertEquals(row.get(field), item.get(field));
        }
    }

    private JSONObject snapshot(ContractHttp.Reply reply) {
        var reference = http.expected(reply.key()).getJSONObject("data");
        var result = http.envelope(reply).getJSONObject("data");
        assertEquals(reference.keySet(), result.keySet());
        for (var field : List.of("targetType", "targetRef", "regionCode", "regionVersion", "state", "collectionHealth",
            "cleanupState", "regionPath", "regionLabel")) assertEquals(reference.get(field), result.get(field), field);
        assertTrue(result.getString("taskId").matches("[a-f0-9]{32}"));
        assertTrue(result.getString("snapshotCursor").matches("[A-Za-z0-9_-]+"));
        var created = Instant.parse(result.getString("createdAt"));
        var updated = Instant.parse(result.getString("updatedAt"));
        assertFalse(updated.isBefore(created));
        assertInstanceOf(Integer.class, result.get("revision"));
        assertEquals(reference.get("revision"), result.get("revision"));
        for (var field : List.of("observedLatest", "lastEvidenceByCamera")) {
            if (reference.containsKey(field)) assertEquals(reference.get(field), result.get(field), field);
        }
        if (reply.key().equals(SKY + "created")) {
            http.cases.bind(reference.getString("taskId"), result.getString("taskId"));
            http.cases.bind(reference.getString("snapshotCursor"), result.getString("snapshotCursor"));
        }
        reply.trace().put("check", "snapshot");
        reply.trace().put("revision", result.get("revision"));
        reply.trace().put("state", result.get("state"));
        return result;
    }

    private void failure(ContractHttp.Reply reply) {
        var reference = http.expected(reply.key());
        var result = http.envelope(reply);
        assertEquals(reference.keySet(), result.keySet());
        for (String field : List.of("message", "retryable")) assertEquals(reference.get(field), result.get(field));
        UUID.fromString(result.getString("requestId"));
        reply.trace().put("check", "error-and-request-id");
    }
}
