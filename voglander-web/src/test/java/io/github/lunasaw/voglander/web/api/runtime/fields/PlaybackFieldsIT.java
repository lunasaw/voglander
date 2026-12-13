package io.github.lunasaw.voglander.web.api.runtime.fields;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSessionHolder;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.node.service.NodeService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@TestPropertySource(properties = {
    "zlm.enable=true", "voglander.protocol-lab.enabled=true", "voglander.protocol-lab.managed-local=false",
    "voglander.protocol-lab.push.auto=true", "voglander.protocol-lab.push.zlm-mode=false",
    "voglander.protocol-lab.push.ffmpeg-path=/synthetic/ffmpeg", "voglander.protocol-lab.push.media-file=/synthetic/source"
})
class PlaybackFieldsIT extends FieldHttp {
    @Autowired LabSessionHolder session;
    @MockitoBean NodeService nodes;

    @Test
    void labConfig() throws Exception {
        var expected = response(17900911).getJSONObject("data");
        String path = "/api/v1/lab/client/config";
        var initial = get(path);
        assertEquals(false, initial.get("targetCustomized"));
        assertEquals(false, initial.get("managedLocal"));
        assertEquals(true, initial.get("pushAuto"));
        assertEquals(false, initial.get("pushZlmMode"));
        assertEquals("/synthetic/ffmpeg", initial.get("ffmpegPath"));
        assertEquals("/synthetic/source", initial.get("mediaFile"));
        var target = new LabSessionHolder.Snapshot(expected.getString("serverId"), expected.getString("serverIp"),
            expected.getInteger("serverPort"), "field.invalid", expected.getString("transport"), null, null);
        session.apply(target);
        try {
            var configured = get(path);
            assertEquals(true, configured.get("targetCustomized"));
            same(expected, configured, "serverId", "serverIp", "serverPort", "transport");
            assertEquals(target.getServerDomain(), configured.get("serverDomain"));
            same(initial, configured, "ffmpegPath", "mediaFile", "managedLocal", "pushAuto", "pushZlmMode");
        } finally {
            session.reset();
        }
        assertEquals(initial, get(path));
    }

    /** Only the loopback ZLM started in this test's isolated network namespace. */
    private void connectToFixture() throws Exception {
        var node = new ZlmNode();
        node.setHost("http://127.0.0.1:19192");
        node.setSecret(Files.readString(Path.of(System.getProperty("fields.zlmKey"))).strip());
        when(nodes.selectNode()).thenReturn(node);
    }

    @Test
    void playbackLinks() throws Exception {
        connectToFixture();
        var config = fullConfiguration();
        verifyLinks(input(9147890, "vgl-17").to(MediaReq.class), config);
        for (int id : List.of(17900857, 17900859)) {
            var address = URI.create(response(id).getJSONObject("data").getString("rtsp"));
            var selected = input(9147890, "vgl-17").to(MediaReq.class);
            selected.setStream(address.getPath().split("/")[2]);
            verifyLinks(selected, config);
        }
    }

    @Test
    void nodeConfiguration() throws Exception {
        connectToFixture();
        int conflicts = verifyConfig(fullConfiguration());
        // Replay the two sparse views and restore the original node. Never infer missing properties.
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var upstream = new AtomicReference<byte[]>();
        server.createContext("/index/api/getServerConfig", exchange -> {
            try (exchange) {
                var body = upstream.get();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var node = new ZlmNode();
        node.setHost("http://127.0.0.1:" + server.getAddress().getPort());
        node.setSecret(UUID.randomUUID().toString());
        when(nodes.selectNode()).thenReturn(node);
        server.start();
        try {
            for (int id : List.of(17900871, 17900874, 17900871)) {
                upstream.set(JSON.toJSONBytes(response(id)));
                conflicts += verifyConfig(rows(id).get(0));
            }
        } finally {
            server.stop(0);
        }
        assertEquals(0, conflicts, "ZLM field type conflicts");
    }

    private JSONObject fullConfiguration() {
        // Read just the literal from the frozen assertion. Never execute a supplied script.
        var script = request(9147890, "vgl-59").getJSONArray("postProcessors").getJSONObject(0).getString("data");
        String marker = "e(d[0]).to.include(";
        assertTrue(script.contains(marker));
        int start = script.indexOf(marker) + marker.length();
        var config = JSON.parseObject(script.substring(start, script.indexOf(");", start)));
        assertEquals(4, config.size());
        return config;
    }

    private int verifyConfig(JSONObject fixture) throws Exception {
        var configs = list("/zlm/api/server/config");
        assertEquals(1, configs.size());
        var fields = configs.get(0);
        var type = endpoint(468965174).getJSONArray("responses").getJSONObject(0).getJSONObject("jsonSchema")
            .getJSONObject("properties").getJSONObject("data").getJSONObject("items");
        var registered = type.getJSONObject("properties");
        int named = 0, extra = 0, empty = 0, errors = 0;
        for (String key : fields.keySet()) {
            boolean known = registered.containsKey(key);
            if (known) named++;
            else extra++;
            var rule = known ? registered.getJSONObject(key) : type.getJSONObject("additionalProperties");
            Object value = fields.get(key);
            if (value == null) empty++;
            if (!"string".equals(rule.get("type")) || !(value instanceof String || value == null && rule.getBooleanValue("nullable"))) {
                errors++;
            }
        }
        Files.writeString(Path.of("target/field-config-counts.tsv"), named + "\t" + extra + "\t" + empty + "\t" + errors + "\n",
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        assertTrue(named > 0);
        assertTrue(fields.entrySet().containsAll(fixture.entrySet()), "ZLM config projection changed");
        return errors;
    }

    private void verifyLinks(MediaReq request, JSONObject ports) throws Exception {
        var urls = write("POST", "/zlm/api/media/play-urls", request).getJSONObject("data");
        var base = "127.0.0.1:";
        var path = "/" + request.getApp() + "/" + request.getStream();
        assertEquals("rtsp://" + base + ports.get("rtsp.port") + path, urls.get("rtsp"));
        assertEquals("rtmp://" + base + ports.get("rtmp.port") + path, urls.get("rtmp"));
        var web = base + ports.get("http.port") + path;
        assertEquals("http://" + web + "/hls.m3u8", urls.get("hls"));
        for (String scheme : List.of("http", "ws")) {
            String prefix = scheme + "://" + web + ".live.";
            assertEquals(prefix + "flv", urls.get(scheme + "Flv"));
            assertEquals(prefix + "ts", urls.get(scheme + "Ts"));
            assertEquals(prefix + "mp4", urls.get(scheme + "Fmp4"));
        }
    }
}
