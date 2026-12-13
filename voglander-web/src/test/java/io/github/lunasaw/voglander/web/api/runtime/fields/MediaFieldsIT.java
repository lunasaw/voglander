package io.github.lunasaw.voglander.web.api.runtime.fields;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.web.api.zlm.req.PushProxyQueryReq;
import io.github.lunasaw.voglander.web.api.zlm.req.PushProxyUpdateReq;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyCreateReq;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyExtendReq;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyQueryReq;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MediaFieldsIT extends FieldHttp {
    private static final String REGION = "/api/v1/media-orchestration";
    private static final String ENABLED = "/api/v1/mediaNode/listEnabled";

    @AfterEach
    void clean() {
        db.update("DELETE FROM tb_media_node");
        db.update("DELETE FROM tb_stream_proxy");
        db.update("DELETE FROM tb_push_proxy");
    }

    @Test
    void nodeOptions() throws Exception {
        assertTrue(list(ENABLED).isEmpty());
        assertTrue(list(REGION + "/node-options").isEmpty());
        for (var node : rows(17900853)) {
            db.update("""
                INSERT INTO tb_media_node(id,server_id,name,host,secret,enabled,hook_enabled,weight,keepalive)
                VALUES(?,?,?,?,?,1,0,?,?)
                """, node.get("id"), node.get("serverId"), node.get("name"), node.get("host"),
                UUID.randomUUID().toString(), node.get("weight"), node.get("keepalive"));
            if (node.getIntValue("id") == 1) assertEquals(rows(17900892), list(REGION + "/node-options"));
        }
        db.update("INSERT INTO tb_media_node(server_id,name,host,secret,enabled) VALUES('off','off','http://127.0.0.1:1',?,0)",
            UUID.randomUUID().toString());
        var nodes = list(ENABLED);
        assertEquals(2, nodes.size());
        for (var fixture : rows(17900853)) {
            var active = nodes.stream().filter(n -> fixture.get("serverId").equals(n.get("serverId"))).findFirst().orElseThrow();
            same(fixture, active, "id", "name", "serverId", "enabled", "hookEnabled", "host", "keepalive", "weight");
        }
        assertEquals(List.of("node-A", "node-B", "off"), list(REGION + "/node-options").stream().map(n -> n.get("id")).toList());
    }

    @Test
    void topology() throws Exception {
        String route = REGION + "/topology";
        var initial = get(route);
        assertEquals(0, initial.get("revision"));
        assertTrue(initial.getJSONObject("deviceRegions").isEmpty());
        assertTrue(initial.getJSONObject("nodes").isEmpty());
        var bind = input(9148038, "vgl4-step-10");
        var id = bind.getJSONObject("nodes").keySet().iterator().next();
        db.update("INSERT INTO tb_media_node(server_id,host,secret) VALUES(?,'http://127.0.0.1:1',?)",
            id, UUID.randomUUID().toString());
        var tags = input(9148038, "vgl4-step-7");
        var tagged = write("PUT", REGION + "/region-tags", tags).getJSONObject("data");
        assertEquals(1, tagged.get("revision"));
        same(tags, tagged, "regionTags");
        assertFalse(bind.getJSONObject("nodes").isEmpty());
        assertFalse(bind.getJSONObject("deviceRegions").isEmpty());
        assertFalse(bind.getJSONObject("nodes").getJSONObject(id).getJSONArray("operations").isEmpty());
        for (var proposal : List.of(bind, input(9148038, "vgl4-step-14"))) {
            var saved = write("PUT", route, proposal).getJSONObject("data");
            assertEquals(proposal.getIntValue("revision") + 1, saved.get("revision"));
            same(proposal, saved, "dispatchEnabled", "regionTags", "deviceRegions", "nodes", "fallbacks");
            assertEquals(saved, get(route));
            call("PUT", route, admin, proposal, 200, 409);
            assertEquals(saved, get(route));
        }
    }

    @Test
    void pushPages() throws Exception {
        String path = "/api/v1/push-proxy";
        var filter = new PushProxyQueryReq();
        filter.setServerId("node-A");
        page(write("POST", path + "/getPage", filter).getJSONObject("data"), 0, 0);
        for (var state : List.of(17900875, 17900879)) {
            for (var item : rows(state)) {
                db.update("""
                    INSERT INTO tb_push_proxy(id,server_id,app,stream,description,schema,status,online_status,dst_url,create_time)
                    VALUES(?,?,?,?,?,?,?,?,?,datetime('2025-01-01',?))
                    """, item.get("id"), item.get("serverId"), item.get("app"), item.get("stream"), item.get("description"),
                    item.get("schema"), item.get("status"), item.get("onlineStatus"), item.get("dstUrl"), "-" + item.get("id") + " seconds");
            }
        }
        proxies(path, filter, 17900875, 1, 10, "dstUrl");
        proxyPages(path, filter, 17900877, 17900878);
        filter.setServerId("node-B");
        proxies(path, filter, 17900879, 1, 10, "dstUrl");
        var edit = rows(17900880).get(0).to(PushProxyUpdateReq.class);
        write("PUT", path + "/update", edit);
        proxies(path, filter, 17900880, 1, 10, "dstUrl");
    }

    @Test
    void streamPages() throws Exception {
        String path = "/api/v1/proxy";
        var filter = new StreamProxyQueryReq();
        filter.setServerId("node-A");
        page(write("POST", path + "/getPage", filter).getJSONObject("data"), 0, 0);
        for (var item : rows(17900883)) {
            db.update("""
                INSERT INTO tb_stream_proxy(id,server_id,app,stream,description,extend,status,online_status,url,create_time)
                VALUES(?,?,?,?,?,?,?,?,?,datetime('2025-01-01',?))
                """, item.get("id"), item.get("serverId"), item.get("app"), item.get("stream"), item.get("description"),
                JSON.toJSONString(item.to(StreamProxyExtendReq.class)), item.get("status"), item.get("onlineStatus"),
                item.get("url"), "-" + item.get("id") + " seconds");
        }
        db.update("INSERT INTO tb_stream_proxy(id,server_id,app,stream,url) VALUES(4,'node-B','live','other','rtmp://127.0.0.1/live/other')");
        proxies(path, filter, 17900883, 1, 10, "url");
        proxyPages(path, filter, 17900884, 17900885);
        var added = rows(17900886).get(0);
        var command = added.to(StreamProxyCreateReq.class);
        command.setStreamProxyExtendReq(added.to(StreamProxyExtendReq.class));
        assertEquals(added.get("id"), write("POST", path + "/add", command).get("data"));
        // Simulate the external online state after the new record exists.
        assertEquals(1, db.update("UPDATE tb_stream_proxy SET online_status=1 WHERE id=?", added.get("id")));
        proxies(path, filter, 17900886, 1, 10, "url");
    }

    private void proxyPages(String path, Object filter, int firstId, int secondId) throws Exception {
        boolean push = filter instanceof PushProxyQueryReq;
        String table = push ? "tb_push_proxy" : "tb_stream_proxy";
        String url = push ? "dst_url" : "url";
        // Keep both original page boundary records and fill only the omitted middle of the first page.
        db.update("UPDATE " + table + " SET create_time='2024-01-01 00:00:00' WHERE id=2");
        for (int i = 0; i < 19; i++) {
            db.update("INSERT INTO " + table + "(id,app,stream,server_id," + url
                + ",create_time) VALUES(?,'live',?,'node-A',?,datetime('2024-01-02',?))",
                -1 - i, "fill-" + i, "rtmp://127.0.0.1/live/fill-" + i, "-" + i + " seconds");
        }
        var first = page(write("POST", path + "/getPage?page=1&size=20", filter).getJSONObject("data"), 21, 20);
        same(rows(firstId).get(0), first.get(0), "id", "serverId", "app", "stream", "description",
            "schema", "status", "onlineStatus", push ? "dstUrl" : "url");
        for (int i = 1; i < 20; i++) {
            assertEquals(-i, first.get(i).get("id"));
            assertEquals("node-A", first.get(i).get("serverId"));
        }
        proxies(path, filter, secondId, 2, 20, push ? "dstUrl" : "url");
        db.update("DELETE FROM " + table + " WHERE id<0");
    }

    private void proxies(String path, Object filter, int mock, int number, int size, String url) throws Exception {
        var data = write("POST", path + "/getPage?page=" + number + "&size=" + size, filter).getJSONObject("data");
        var expected = rows(mock);
        var actual = page(data, response(mock).getJSONObject("data").getIntValue("total"), expected.size());
        for (int i = 0; i < expected.size(); i++) {
            same(expected.get(i), actual.get(i), "id", "serverId", "app", "stream", "description", "schema", "status", "onlineStatus", url);
        }
    }
}
