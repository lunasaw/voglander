package io.github.lunasaw.voglander.web.api.medianode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.service.MediaNodeService;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;

@DirtiesContext
class MediaNodeQueryTest extends BaseAsyncTest {
    private static final String NODES = "/api/v1/mediaNode";
    private static final String OPTIONS = "/api/v1/media-orchestration/node-options";
    private static final String PAGE = "/pageListByEntity/1/10";
    private static final LocalDateTime CREATED = LocalDateTime.of(2025, 1, 2, 3, 4, 5);
    private static final String MEMBER = "node-reader";

    @TempDir static Path directory;
    @Autowired private MediaNodeService storage;
    @Autowired private JdbcTemplate db;
    private final HttpClient client = HttpClient.newHttpClient();
    private String admin;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("nodes.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @BeforeEach
    void seed() {
        admin = JwtUtils.generateAccessToken(1L, "admin");
        for (int i = 1; i >= 0; i--) {
            var node = new MediaNodeDO();
            node.setId(7100L + i);
            node.setCreateTime(CREATED.plusDays(i));
            node.setUpdateTime(CREATED.plusDays(i).plusMinutes(1));
            node.setServerId(i == 0 ? "z-node" : "a-node");
            node.setName(i == 0 ? "" : "north gate");
            node.setHost("192.0.2." + i);
            node.setSecret("fixture-" + i);
            node.setEnabled(i == 1);
            node.setHookEnabled(i == 1);
            node.setWeight(i);
            node.setKeepalive((long) i);
            node.setStatus(i);
            node.setDescription(i == 0 ? "" : "north");
            node.setExtend(i == 0 ? "" : null);
            assertTrue(storage.save(node));
        }
    }

    @AfterEach
    void cleanUp() {
        db.update("DELETE FROM tb_media_node WHERE id IN (7100, 7101)");
        db.update("DELETE FROM tb_user WHERE username = ?", MEMBER);
    }

    @Test
    void pageUsesAllBoundFieldsIncludingZeroFalseAndEmptyString() throws Exception {
        for (String condition : List.of("id=7100", "createTime=" + CREATED, "updateTime=" + CREATED.plusMinutes(1),
            "serverId=z-node", "name=", "host=192.0.2.0", "secret=fixture-0", "enabled=false", "hookEnabled=false",
            "weight=0", "keepalive=0", "status=0", "description=", "extend=", "status=0&enabled=false&name=")) {
            var page = read(PAGE + "?" + condition).getJSONObject("data");
            assertEquals(1, page.getIntValue("total", -1), condition);
            var items = page.getJSONArray("items");
            assertEquals(1, items.size(), condition);
            assertEquals(7100, items.getJSONObject(0).getLongValue("id"), condition);
        }
        for (String condition : List.of("name=north", "host=192.0", "id=7101&hookEnabled=false", "extend=raw")) {
            var page = read(PAGE + "?" + condition).getJSONObject("data");
            assertEquals(0, page.getIntValue("total", -1), condition);
            assertTrue(page.getJSONArray("items").isEmpty(), condition);
        }
    }

    @Test
    void bothPagesKeepIdOrderAndTotalBeyondLastPage() throws Exception {
        for (String route : List.of("/pageList/", "/pageListByEntity/")) {
            for (int page = 1; page <= 3; page++) {
                var data = read(route + page + "/1").getJSONObject("data");
                assertEquals(2, data.getIntValue("total"));
                var items = data.getJSONArray("items");
                assertEquals(page == 3 ? 0 : 1, items.size());
                if (page < 3) {
                    assertEquals(7099 + page, items.getJSONObject(0).getLongValue("id"));
                }
            }
        }
    }

    @Test
    void listUsesPartialNameAndHostWhileGetUsesExactValues() throws Exception {
        for (String condition : List.of("name=north", "host=2.1")) {
            var rows = read("/list?" + condition).getJSONArray("data");
            assertEquals(1, rows.size());
            assertEquals("a-node", rows.getJSONObject(0).getString("serverId"));
            assertEquals("节点不存在", request(NODES + "/get?" + condition, admin, 200, 500).getString("msg"));
        }
        assertEquals(2, read("/list?name=&id=9&hookEnabled=false&weight=99").getJSONArray("data").size());
        assertTrue(read("/list?serverId=a").getJSONArray("data").isEmpty());
        var node = read("/get?name=&enabled=false&status=0&host=192.0.2.0&serverId=z-node&id=7101&hookEnabled=true")
            .getJSONObject("data");
        assertEquals(7100, node.getLongValue("id"));
        assertFalse(node.getBoolean("enabled"));
        assertFalse(node.getBoolean("hookEnabled"));
    }

    @Test
    void nodeOptionsRequireSiteAdminAndIncludeDisabledNodesWithoutSecrets() throws Exception {
        db.update("INSERT INTO tb_user(username,password) VALUES (?,?)", MEMBER, UUID.randomUUID().toString());
        Long id = db.queryForObject("SELECT id FROM tb_user WHERE username=?", Long.class, MEMBER);
        String member = JwtUtils.generateAccessToken(id, MEMBER);
        for (String route : List.of("/get?serverId=z-node", "/list", PAGE, "/pageList/1/10")) {
            request(NODES + route, null, 401, 401);
            assertEquals(read(route), request(NODES + route, member, 200, 0));
        }
        request(OPTIONS, null, 401, 401);
        request(OPTIONS, member, 403, 403);
        var options = request(OPTIONS, admin, 200, 0).getJSONArray("data");
        assertEquals(2, options.size());
        assertEquals("a-node", options.getJSONObject(0).getString("id"));
        assertEquals("z-node", options.getJSONObject(1).getString("id"));
        assertFalse(options.toJSONString().contains("fixture"));
        assertEquals(2, storage.count());
    }

    private JSONObject read(String route) throws Exception {
        return request(NODES + route, admin, 200, 0);
    }

    private JSONObject request(String route, String token, int status, int code) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + route)).timeout(Duration.ofSeconds(10));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(status, response.statusCode(), route);
        var body = JSON.parseObject(response.body());
        assertEquals(code, body.getInteger("code"), route);
        return body;
    }
}
