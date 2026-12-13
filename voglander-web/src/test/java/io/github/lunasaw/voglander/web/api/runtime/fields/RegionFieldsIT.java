package io.github.lunasaw.voglander.web.api.runtime.fields;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionDispatchStore;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.CreateCommand;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Binding;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Replacement;
import io.github.lunasaw.voglander.web.api.channel.req.DeviceChannelQueryReq;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {
    "voglander.image.region-rules.scheduler-enabled=true", "voglander.task.runtime-enabled=true",
    "voglander.image.region-rules.poll-ms=3600000", "voglander.device-map.enabled=true",
    "voglander.device-map.coordinate-system=WGS84",
    "voglander.device-map.evidence-bindings=camera=34020000001320007801,no_fix=34020000001320007802"
})
class RegionFieldsIT extends FieldHttp {
    static final String DIRECTORY = "/api/v1/image-collection-tasks/regions";
    static final String RULES = "/api/v1/image-collection-region-rules";
    static final String SETTINGS = "/business-settings/image-collection-regions";
    static final String CAMERA = "34020000001320007801";
    static final String OTHER = "34020000001320007802";
    static final String CHANNEL = "34020000001320007591";
    @Autowired ImageCollectionRegionDispatchStore evaluations;

    @AfterEach
    void clean() {
        db.update("DELETE FROM tb_image_collection_region_evaluation");
        db.update("DELETE FROM tb_image_collection_region_rule");
        db.update("DELETE FROM tb_device_position");
        db.update("DELETE FROM tb_device_channel");
        db.update("DELETE FROM tb_device");
        db.update("UPDATE tb_image_collection_region_setting SET revision=0,region_version=NULL,contents=NULL");
    }

    private void camera(String device, String name, String channel) {
        db.update("""
            INSERT INTO tb_device(device_id,type,status,name,ip,port,server_ip)
            VALUES(?,1,1,?,'127.0.0.1',5060,'127.0.0.1')
            """, device, name);
        db.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES(?,?,1,?)", device, channel, "全景");
    }

    private void assign(List<Binding> bindings) throws Exception {
        var previous = get(SETTINGS);
        var command = new Replacement(previous.getString("regionVersion"), previous.getLong("revision"),
            bindings, previous.getString("catalogIdentity"));
        var saved = write("PUT", SETTINGS + "/confirmed", command).getJSONObject("data");
        assertEquals(previous.getLongValue("revision") + 1, saved.getLongValue("revision"));
        assertEquals(saved, get(SETTINGS));
    }

    @Test
    void directoryAndCameras() throws Exception {
        var tree = get(DIRECTORY);
        String version = tree.getString("regionVersion");
        assertEquals("fixture-v1", version);
        assertFalse(tree.getString("catalogIdentity").isBlank());
        var roots = tree.getJSONArray("items");
        assertEquals(1, roots.size());
        var root = roots.getJSONObject(0);
        assertEquals("440000", root.get("code"));
        assertEquals("PROVINCE", root.get("level"));
        assertNull(root.get("parentCode"));
        assertEquals(true, root.get("hasChildren"));
        call("GET", DIRECTORY + "?parentCode=440000&regionVersion=stale", admin, null, 200, 409);
        assertEquals(tree, get(DIRECTORY));
        var branch = get(DIRECTORY + "?parentCode=440000&regionVersion=" + version);
        same(tree, branch, "regionVersion", "catalogIdentity");
        var children = branch.getJSONArray("items").toJavaList(JSONObject.class);
        assertEquals(List.of("440100", "440300", "440600"), children.stream().map(r -> r.getString("code")).sorted().toList());
        for (var current : children) {
            assertEquals(root.get("code"), current.get("parentCode"));
            assertEquals("CITY", current.get("level"));
            assertEquals(false, current.get("hasChildren"));
            assertFalse(current.getString("label").isBlank());
        }
        String city = DIRECTORY + "/440100/cameras?regionVersion=" + version;
        assertEquals(List.of(), get(city).get("items"));
        var first = rows(17900834).get(0);
        var second = rows(17900835).get(0);
        camera(first.getString("deviceId"), first.getString("deviceName"), first.getString("channelId"));
        camera(second.getString("deviceId"), second.getString("deviceName"), second.getString("channelId"));
        assign(List.of(new Binding("D0", "C0", "440100"), new Binding("D1", "C1", "440300")));
        for (var code : List.of("440000", "440100", "440300", "440600")) {
            var data = get(DIRECTORY + "/" + code + "/cameras?regionVersion=" + version);
            same(tree, data, "regionVersion", "catalogIdentity");
            var items = data.getJSONArray("items").toJavaList(JSONObject.class);
            var ids = switch (code) {
                case "440000" -> List.of("D0", "D1");
                case "440100" -> List.of("D0");
                case "440300" -> List.of("D1");
                default -> List.of();
            };
            assertEquals(ids, items.stream().map(r -> r.get("deviceId")).toList());
            for (var item : items) {
                // Directory carries the version for all items, Camera has no per-item version.
                assertFalse(item.containsKey("regionVersion"));
                boolean south = "D0".equals(item.get("deviceId"));
                same(south ? first : second, item, "deviceName", "channelName", "deviceId", "channelId");
                assertEquals(south ? "440100" : "440300", item.get("regionCode"));
            }
        }
    }

    @Test
    void regionRules() throws Exception {
        assertEquals(List.of(), get(RULES).get("items"));
        String version = get(DIRECTORY).getString("regionVersion");
        var input = new CreateCommand(rows(17901000).get(0).getString("taskName"), "440100", version, 60);
        var one = write("POST", RULES, input).getJSONObject("data");
        String id = one.getString("ruleId");
        assertFalse(id.isBlank());
        assertEquals("WAITING_FOR_DEVICES", one.get("executionState"));
        assertEquals(one, get(RULES).getJSONArray("items").getJSONObject(0));
        assertNull(one.get("lastEvaluatedAtMs"));
        var other = write("POST", RULES, new CreateCommand("Second", "440300", version, 60)).getJSONObject("data");
        long stamp = System.currentTimeMillis();
        evaluations.evaluate(id, stamp, true);
        evaluations.evaluate(other.getString("ruleId"), stamp, false);
        var first = get(RULES + "?limit=1");
        var cursor = first.getString("nextCursor");
        assertEquals(cursor, first.getJSONArray("items").getJSONObject(0).get("ruleId"));
        var last = get(RULES + "?limit=1&after=" + cursor);
        assertNull(last.get("nextCursor"));
        assertEquals(1, first.getJSONArray("items").size());
        assertEquals(1, last.getJSONArray("items").size());
        var expected = Map.of(id, one, other.getString("ruleId"), other);
        var page = List.of(first.getJSONArray("items").getJSONObject(0), last.getJSONArray("items").getJSONObject(0));
        assertEquals(expected.keySet().stream().sorted().toList(), page.stream().map(i -> i.get("ruleId")).toList());
        for (var item : page) {
            var source = expected.get(item.getString("ruleId"));
            same(source, item, "taskName", "regionCode", "regionVersion", "intervalSeconds", "ownerId", "createdAtMs", "updatedAtMs");
            time(item, "createdAtMs");
            time(item, "updatedAtMs");
            assertEquals(1, item.get("ownerId"));
            assertEquals("ENABLED", item.get("definitionState"));
            assertEquals(0, item.get("revision"));
            assertEquals(stamp, item.get("lastEvaluatedAtMs"));
            assertEquals(source == one ? "ELIGIBLE" : "WAITING_FOR_DEVICES", item.get("executionState"));
            var path = item.getJSONArray("regionPath");
            assertEquals(2, path.size());
            for (var label : path.toJavaList(JSONObject.class)) assertFalse(label.containsKey("hasChildren"));
            assertEquals("440000", path.getJSONObject(0).get("code"));
            assertEquals("广东省", path.getJSONObject(0).get("label"));
            assertEquals(item.get("regionCode"), path.getJSONObject(1).get("code"));
            assertEquals(source == one ? "广州市" : "深圳市", path.getJSONObject(1).get("label"));
        }
        var disabled = write("POST", RULES + "/" + id + "/disable", null).getJSONObject("data");
        assertEquals(1, disabled.get("revision"));
        assertEquals("DISABLED", disabled.get("definitionState"));
        assertEquals("DISABLED", disabled.get("executionState"));
        assertTrue(get(RULES).getJSONArray("items").contains(disabled));
    }

    @Test
    void deviceMap() throws Exception {
        String path = "/api/v1/device-map";
        assertEquals(response(17900980).getJSONObject("data").get("devices"), get(path).get("devices"));
        camera(CAMERA, "Synthetic Map A", CHANNEL);
        camera(OTHER, "Synthetic Map B", "34020000001320007592");
        Instant received = Instant.now();
        db.update("""
            INSERT INTO tb_device_position(device_id,longitude,latitude,position_time,create_time)
            VALUES(?,'121.4321234','31.2084567',?,?)
            """, CAMERA, received.minusSeconds(2).toString(), received.toString());
        assign(List.of(new Binding(CAMERA, CHANNEL, "440100")));
        var map = get(path);
        assertEquals("WGS84", map.get("coordinateSystem"));
        assertEquals("", map.get("webKey"));
        assertEquals(Map.of("camera", CAMERA, "no_fix", OTHER), map.get("bindings"));
        var pins = map.getJSONArray("devices").toJavaList(JSONObject.class);
        assertEquals(2, pins.size());
        for (int i = 0; i < pins.size(); i++) {
            var pin = pins.get(i);
            assertEquals(i == 0 ? CAMERA : OTHER, pin.get("deviceId"));
            assertEquals(i == 0 ? "Synthetic Map A" : "Synthetic Map B", pin.get("name"));
            assertEquals(1, pin.get("status"));
            assertEquals("WGS84", pin.get("coordinateSystem"));
            assertEquals("GB28181", pin.get("protocol"));
            assertEquals(false, pin.get("startupExample"));
            assertEquals(List.of(), pin.get("startupHistory"));
            assertNull(pin.get("onvifId"));
        }
        var fixed = pins.get(0);
        assertEquals(List.of(121.4321234, 31.2084567), fixed.getJSONArray("raw").toJavaList(Double.class));
        for (var field : List.of("reportedAt", "receivedAt")) {
            assertEquals(field.equals("reportedAt") ? received.minusSeconds(2) : received, Instant.parse(fixed.getString(field)));
            assertNull(pins.get(1).get(field));
        }
        assertEquals("440100", fixed.getJSONArray("regionPath").getJSONObject(1).get("code"));
        assertNull(pins.get(1).get("raw"));
        assertEquals(List.of(), pins.get(1).get("regionPath"));
    }

    @Test
    void channelPages() throws Exception {
        String path = "/api/v1/deviceChannel/getPage?page=";
        var filter = new DeviceChannelQueryReq();
        filter.setDeviceId(CAMERA);
        camera(CAMERA, "Channel owner", CHANNEL);
        camera(OTHER, "Not the owner", "34020000001320007592");
        var samples = rows(17900915);
        for (int i = 0; i < samples.size(); i++) {
            var row = samples.get(i);
            db.update("""
                INSERT INTO tb_device_channel(device_id,channel_id,name,create_time)
                VALUES(?,?,?,datetime('2025-01-01', ?))
                """, CAMERA, row.get("channelId"), row.get("name"), "-" + i + " seconds");
        }
        for (int i = 1; i <= 3; i++) {
            var row = page(write("POST", path + i + "&size=1", filter).getJSONObject("data"), 3, 1).get(0);
            assertEquals(CAMERA, row.get("deviceId"));
            if (i == 1) assertEquals(CHANNEL, row.get("channelId"));
            else same(rows(17900915).get(i - 2), row, "channelId", "name");
        }
        db.update("DELETE FROM tb_device_channel WHERE device_id=? AND channel_id=?", CAMERA, CHANNEL);
        var pair = page(write("POST", path + "1&size=2", filter).getJSONObject("data"), 2, 2);
        for (int i = 0; i < pair.size(); i++) same(samples.get(i), pair.get(i), "name", "channelId");
        db.update("DELETE FROM tb_device_channel WHERE device_id=?", CAMERA);
        page(write("POST", path + "1", filter).getJSONObject("data"), 0, 0);
    }
}
