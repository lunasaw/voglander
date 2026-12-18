package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import io.github.lunasaw.voglander.client.service.device.Gb28181DeviceCommandService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabChannelHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Public CI checks the evidence writer. The private HTTP suite has its own explicit Surefire selector. */
class ApifoxContractTest {
    @TempDir Path directory;

    @Test
    void rejectsMissingRunIdAndStaleEvidence() throws Exception {
        var target = directory.resolve("case.json");
        String digest = "1".repeat(64);
        String run = "2".repeat(64);
        var observations = new JSONArray();
        assertThrows(IllegalArgumentException.class,
            () -> ContractHttp.writeEvidence(target, "case", null, digest, observations));
        assertFalse(Files.exists(target));
        ContractHttp.writeEvidence(target, "case", run, digest, observations);
        assertThrows(FileAlreadyExistsException.class,
            () -> ContractHttp.writeEvidence(target, "case", "3".repeat(64), digest, observations));
        var stored = JSONObject.parseObject(Files.readString(target));
        assertEquals(run, stored.get("runId"));
        assertEquals(digest, stored.get("contractSha256"));
        assertEquals("case", stored.get("case"));
        assertEquals(observations, stored.get("requests"));
    }

    /** Explicit private-contract suite. No target URL or credentials are accepted from callers. */
    @SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "voglander.protocol-lab.enabled=true", "voglander.protocol-lab.managed-local=true",
            "voglander.tianyan.enabled=false"
        })
    static class BusinessTest extends PairedHttpSupport {
        private static final String ROLE = "pair:role:";
        private static final String LAB = "pair:gb:";
        private static final String LIST = "/system/role/list?name=" + URLEncoder.encode("巡检", StandardCharsets.UTF_8)
            + "&pageNum=1&pageSize=10";
        private static final String ROLE_ROOT = "/system/role";
        private static final String LAB_ROOT = "/api/v1/lab/client/platform";
        private final Set<Integer> displaced = new HashSet<>();

        @Autowired VoglanderSipClientProperties client;
        @MockitoBean Gb28181DeviceCommandService commands;
        @MockitoBean LabMediaPushService push;
        @MockitoBean LabSipClient sip;
        @Autowired LabChannelHolder channels;
        @MockitoBean MediaPlayService media;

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
                    var invalid = http.cases.roleWrite(ROLE + "invalid", null);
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
            var reply = http.send(key, "GET", http.cases.path(key), admin, null);
            var data = http.envelope(reply).getJSONObject("data");
            var expected = http.expected(key).getJSONObject("data");
            assertEquals(Set.of("items", "total"), data.keySet());
            var rows = data.getJSONArray("items").toJavaList(JSONObject.class);
            assertEquals(rows.size(), data.get("total"));
            var fixture = expected.getJSONArray("items");
            assertEquals(fixture.size(), synthetic == null ? 0 : 1);
            reply.trace().put("check", "synthetic-role-projection");
            reply.trace().put("actualRows", rows.size());
            reply.trace().put("expectedSyntheticRows", fixture.size());
            reply.trace().put("totalPresent", data.containsKey("total"));
            if (system.isEmpty()) {
                assertNull(synthetic);
                var existing = jdbc.queryForList("SELECT id FROM tb_role ORDER BY id", Long.class);
                assertFalse(existing.isEmpty());
                assertEquals(existing, rows.stream().map(row -> row.getLong("id")).sorted().toList());
                return rows;
            }
            assertEquals(system.size() + fixture.size(), rows.size());
            assertTrue(rows.containsAll(system), "Pre-existing role rows must not change");
            if (synthetic != null) {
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
            // Move only collisions in the temporary SQLite database. Preserve child and grant references.
            int id = row.getIntValue("id");
            assertTrue(id > 0);
            if (count("SELECT COUNT(*) FROM tb_menu WHERE id=?", id) != 0) {
                assertTrue(displaced.add(id));
                moveMenu(id, -id);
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
            int id = row.getIntValue("id");
            if (displaced.remove(id)) moveMenu(-id, id);
        }

        private void moveMenu(int from, int to) {
            assertEquals(1, jdbc.update("UPDATE tb_menu SET id=? WHERE id=?", to, from));
            jdbc.update("UPDATE tb_menu SET parent_id=? WHERE parent_id=?", to, from);
            jdbc.update("UPDATE tb_role_menu SET menu_id=? WHERE menu_id=?", to, from);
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
            return http.cases.roleWrite(ROLE + "updated", source);
        }

        private void emptyRolePage() throws Exception {
            var key = ROLE + "empty";
            var actual = http.json(key, "GET", LIST, admin, null);
            var expected = http.expected(key);
            assertEquals(expected.keySet(), actual.keySet());
            var page = actual.getJSONObject("data");
            assertEquals(Set.of("items", "total"), page.keySet());
            assertEquals(0, page.get("total"));
            assertEquals(expected.getJSONObject("data").get("items"), page.get("items"));
            assertTrue(page.getJSONArray("items").isEmpty());
        }

        private long createRole() throws Exception {
            emptyRolePage();
            var creation = http.cases.roleWrite(ROLE + "created", null);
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
                var request = Map.of("enabled", !original.getJSONObject("data").getBoolean("enabled"));
                var failed = http.send("page:BusinessSettings:labFailure", "PUT", path, admin, request);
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
                var failed = http.send(key + "readFailed", "GET", path, admin, null);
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
            var action = "preview:547579764";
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
                http.exact(action, "POST", command, admin, http.cases.body(action, 441341721));
                var first = new FutureTask<>(() -> http.send(source, "GET", path, admin, null));
                new Thread(first, "isolated-flv-reader").start();
                try {
                    assertTrue(reading.await(5, TimeUnit.SECONDS));
                    http.exact(LAB + "busy", "GET", path, admin, null);
                } finally {
                    release.countDown();
                }
                http.checkBytes(first.get(5, TimeUnit.SECONDS), "video/x-flv", bytes);
                verify(media).keepAlive(stream);
                http.exact(action, "POST", command, admin, http.cases.body(action, 441341722));
                verify(media).closeStream(stream);
                verify(push).stop();
            } finally {
                upstream.stop(0);
            }
            http.exact(LAB + "noPlayback", "GET", path, admin, null);
        }
    }
}
