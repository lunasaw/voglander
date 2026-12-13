package io.github.lunasaw.voglander.web.api.runtime.fields;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysis;
import io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginRegistry.ImportReceipt;
import io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginRegistry.TrustedIntake;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

class SettingsFieldsIT extends FieldHttp {
    @Autowired StartupAnalysis analysis;
    @MockitoBean TrustedIntake intake;

    @AfterEach
    void clean() {
        db.update("DELETE FROM tb_onvif_device");
        db.update("DELETE FROM tb_device WHERE type=3");
        db.update("DELETE FROM tb_media_node");
        db.update("DELETE FROM tb_onvif_network_setting");
        db.update("DELETE FROM tb_vision_plugin_version");
        db.update("DELETE FROM tb_business_setting_kv");
        db.update("DELETE FROM tb_user WHERE username='sample-reader'");
    }

    @Test
    void startupSamples() throws Exception {
        String path = "/business-settings/startup-samples";
        String password = UUID.randomUUID().toString();
        db.update("INSERT INTO tb_user(username,password) VALUES('sample-reader',?)", PasswordUtils.encode(password));
        call("GET", path, login("sample-reader", password), null, 403, 403);
        var samples = get(path);
        same(response(17900935).getJSONObject("data"), samples, "source", "schemaVersion");
        // An empty historical contribution still leaves the bundled samples.
        var items = samples.getJSONArray("items").toJavaList(JSONObject.class);
        assertEquals(8, items.size());
        assertEquals(8, items.stream().map(item -> item.get("id")).distinct().count());
        for (var item : items) {
            for (var field : List.of("category", "type", "id", "title", "exampleValue", "note")) {
                assertFalse(assertInstanceOf(String.class, item.get(field)).isBlank(), field);
            }
        }
        assertEquals(2, items.stream().filter(i -> "MEDIA".equals(i.get("category"))).count());
        assertEquals(2, items.stream().filter(i -> "IMAGE_COLLECTION".equals(i.get("category"))).count());
    }

    private void node(String server) {
        db.update("""
            INSERT INTO tb_media_node(server_id,name,enabled,host,secret,status,keepalive)
            VALUES(?,?,1,'http://127.0.0.1:1',?,1,?)
            """, server, server, UUID.randomUUID().toString(), System.currentTimeMillis());
    }

    @Test
    void startupHealth() throws Exception {
        health(0, 0);
        node("health-a");
        node("health-b");
        health(2, 2);
        node("health-c");
        health(3, 3);
        db.update("UPDATE tb_media_node SET keepalive=0 WHERE server_id='health-a'");
        health(3, 2);
    }

    private void health(int configured, int healthy) throws Exception {
        analysis.refresh();
        long end = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < end) {
            var rows = get("/business-settings/startup-analysis").getJSONArray("items").toJavaList(JSONObject.class);
            assertEquals(6, rows.size());
            assertEquals(6, rows.stream().map(i -> i.get("id")).distinct().count());
            var zlm = rows.stream().filter(i -> "zlm".equals(i.get("id"))).findFirst().orElseThrow();
            for (var item : rows) {
                if (item == zlm) continue;
                assertNull(item.get("configuredCount"));
                assertNull(item.get("healthyCount"));
            }
            if (Integer.valueOf(configured).equals(zlm.get("configuredCount"))
                && Integer.valueOf(healthy).equals(zlm.get("healthyCount"))) {
                if (configured == 0) assertEquals("NOT_CONFIGURED", zlm.get("status"));
                else if (healthy == configured) {
                    var fixture = rows(configured == 2 ? 17900932 : 17900933).get(1);
                    same(fixture, zlm, "id", "status", "reason", "configuredCount", "healthyCount");
                } else assertTrue(List.of("STARTING", "DOWN").contains(zlm.get("status")));
                return;
            }
            Thread.sleep(100);
        }
        fail("Startup probe did not reflect the expected heartbeat counts");
    }

    private record NetworkChange(List<String> allowedSubnets, boolean discoveryEnabled, long expectedVersion) {}
    private record Enrollment(String name, String node, String address) {}

    @Test
    void networkAndDevices() throws Exception {
        String network = "/business-settings/onvif-network";
        String devices = "/api/v1/onvif/devices";
        var initial = get(network);
        assertEquals(0, initial.get("version"));
        assertEquals(true, initial.get("usingDeploymentDefaults"));
        assertNull(initial.get("updatedAt"));
        var expected = response(17900944).getJSONObject("data");
        var command = new NetworkChange(expected.getJSONArray("allowedSubnets").toJavaList(String.class),
            expected.getBooleanValue("discoveryEnabled"), initial.getLongValue("version"));
        var saved = write("PUT", network, command).getJSONObject("data");
        same(expected, saved, "allowedSubnets", "discoveryEnabled", "version", "usingDeploymentDefaults", "limitToDeploymentSubnets");
        assertTrue(Instant.parse(saved.getString("updatedAt")).isAfter(Instant.EPOCH));
        assertEquals(saved, get(network));
        call("PUT", network, admin, command, 409, 409);
        assertEquals(saved, get(network));
        assertTrue(list(devices).isEmpty());

        var cameras = rows(17900901);
        String node = cameras.get(0).getString("node");
        node(node);
        var ids = new HashMap<String, Enrollment>();
        String firstId = null;
        for (var camera : cameras) {
            // TEST-NET addresses are not enrollable. Use the approved isolated subnet for the same host suffix.
            String original = URI.create(camera.getString("address")).getHost();
            String subnet = command.allowedSubnets().get(0);
            String host = subnet.substring(0, subnet.lastIndexOf('.')) + original.substring(original.lastIndexOf('.'));
            var input = new Enrollment(camera.getString("name"), node, camera.getString("address").replace(original, host));
            var created = write("POST", devices, input).getJSONObject("data");
            var id = created.getString("id");
            assertFalse(id.isBlank());
            assertNull(ids.put(id, input));
            if (firstId == null) firstId = id;
            if (ids.size() == 2) checkDevices(list(devices), ids);
        }
        assertTrue(ids.size() > 10);
        checkDevices(list(devices), ids);
        var rename = new Enrollment(rows(17900910).get(0).getString("name"), node, ids.get(firstId).address());
        write("PUT", devices + "/" + firstId, rename);
        ids.put(firstId, rename);
        checkDevices(list(devices), ids);
    }

    private void checkDevices(List<JSONObject> cameras, Map<String, Enrollment> expected) {
        assertEquals(expected.size(), cameras.size());
        var remaining = new HashMap<>(expected);
        for (var row : cameras) {
            var input = remaining.remove(row.getString("id"));
            assertNotNull(input);
            assertEquals(input.name(), row.get("name"));
            assertEquals(input.address(), row.get("address"));
            assertEquals(input.node(), row.get("node"));
        }
        assertTrue(remaining.isEmpty());
    }

    @Test
    void runtimeAndPlugins() throws Exception {
        String runtime = "/business-settings/runtime";
        String key = runtime + "/pythonPluginManagementEnabled";
        String list = "/api/v1/vision/plugin-versions";
        for (var row : get(runtime).getJSONArray("items").toJavaList(JSONObject.class)) {
            assertEquals(0, row.get("version"));
            assertEquals("DEFAULT", row.get("source"));
            assertNull(row.get("updatedAt"));
        }
        for (int state : List.of(17900223, 17900225)) {
            var saved = write("PUT", key, input(9147975, state == 17900223 ? "vgl-12" : "vgl-11")).getJSONObject("data");
            var settings = get(runtime).getJSONArray("items").toJavaList(JSONObject.class);
            assertEquals(2, settings.size());
            for (var fixture : rows(state)) {
                var item = settings.stream().filter(i -> fixture.get("key").equals(i.get("key"))).findFirst().orElseThrow();
                same(fixture, item, "key", "type", "version", "value", "source");
                if ("DEFAULT".equals(item.get("source"))) assertNull(item.get("updatedAt"));
                else {
                    assertEquals(saved, item);
                    assertTrue(Instant.parse(item.getString("updatedAt")).isAfter(Instant.EPOCH));
                }
            }
            if (state == 17900223) call("GET", list, admin, null, 403, 403);
        }
        assertTrue(list(list).isEmpty());
        var upload = input(9148015, "vgl4-step-5");
        var receipt = new ImportReceipt("single-site", "vgl.synthetic", "1.2.3", upload.getString("zipSha256"),
            "c".repeat(64), List.of("cpu"));
        when(intake.find(receipt.site(), upload.getString("uploadRef"))).thenReturn(receipt);
        var registered = write("POST", list, upload).getJSONObject("data");
        assertEquals("UPLOADED", registered.get("state"));
        assertEquals(List.of(registered), list(list));
        // Set the worker's completed prerequisite without invoking a real image builder or a task.
        assertEquals(1, db.update("""
            UPDATE tb_vision_plugin_version SET lifecycle_state='SELF_TESTED',revision=3,evidence_sha256=?,image_set=?
            WHERE plugin_id=? AND revision=0
            """, "d".repeat(64), "cpu=" + "e".repeat(64), receipt.pluginId()));
        String path = list + "/" + receipt.pluginId() + "/" + receipt.version();
        int revision = 3;
        for (var action : List.of("approve", "publish", "revoke")) {
            int step = switch (action) { case "approve" -> 11; case "publish" -> 16; default -> 21; };
            var result = write("POST", path + "/" + action, input(9148015, "vgl4-step-" + step)).getJSONObject("data");
            assertEquals(List.of(result), list(list));
            same(registered, result, "pluginId", "version", "profiles", "zipSha256", "manifestSha256");
            assertEquals(++revision, result.get("revision"));
            assertEquals(List.of("APPROVED", "PUBLISHED", "REVOKED").get(revision - 4), result.get("state"));
            assertTrue(Instant.parse(result.getString("updatedAt")).isAfter(Instant.EPOCH));
        }
        assertEquals(receipt.pluginId(), registered.get("pluginId"));
        assertEquals(receipt.version(), registered.get("version"));
        assertEquals(receipt.zipSha256(), registered.get("zipSha256"));
        assertEquals(receipt.manifestSha256(), registered.get("manifestSha256"));
        assertEquals(receipt.profiles(), registered.get("profiles"));
    }
}
