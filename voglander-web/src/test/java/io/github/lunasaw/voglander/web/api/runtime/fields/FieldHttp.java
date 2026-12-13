package io.github.lunasaw.voglander.web.api.runtime.fields;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.web.api.auth.vo.LoginReq;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Private Apifox acceptance. Use a fresh database per class and retain no response bodies. */
@DirtiesContext
abstract class FieldHttp extends BaseAsyncTest {
    @TempDir static Path directory;
    static final String PASSWORD = UUID.randomUUID().toString();
    private static final HttpClient HTTP = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private static JSONObject contract;
    @Autowired JdbcTemplate db;
    String admin;
    private Path report;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("fields.db") + "?busy_timeout=10000");
        properties.add("user.home", directory::toString);
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
        properties.add("voglander.bootstrap.admin-password", () -> PASSWORD);
        properties.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
    }

    @BeforeEach
    void open(TestInfo info) throws Exception {
        report = Path.of("target", "field-" + getClass().getSimpleName() + "-" + info.getTestMethod().orElseThrow().getName() + ".tsv");
        Files.deleteIfExists(report);
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("fields.db"), Path.of(file)));
        if (contract == null) {
            byte[] bytes = Files.readAllBytes(Path.of(System.getProperty("fields.contract")));
            assertEquals("e424053234d89b19f8380ee624d28ee005abd2fec24e1bc47dc1001a3e3dadc0",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            contract = JSON.parseObject(bytes);
            assertEquals(6629203, contract.get("projectId"));
            assertEquals(6336767, contract.get("branchId"));
        }
        admin = login("admin", PASSWORD);
    }

    static JSONObject response(int mockId) {
        var rule = contract.getJSONArray("mocks").toJavaList(JSONObject.class).stream()
            .filter(m -> m.getIntValue("id") == mockId).findFirst().orElseThrow();
        var response = rule.getJSONObject("response");
        assertEquals(200, response.get("code"));
        var body = JSON.parseObject(response.getString("bodyData"));
        assertEquals(0, body.get("code"));
        return body;
    }

    static JSONObject endpoint(int id) {
        return contract.getJSONArray("endpoints").toJavaList(JSONObject.class).stream()
            .filter(e -> e.getIntValue("id") == id).findFirst().orElseThrow();
    }

    static JSONObject request(int scenarioId, String step) {
        var scenario = contract.getJSONArray("scenarioIndex").toJavaList(JSONObject.class).stream()
            .filter(s -> s.getIntValue("id") == scenarioId).findFirst().orElseThrow();
        return scenario.getJSONArray("steps").toJavaList(JSONObject.class).stream()
            .filter(s -> step.equals(s.getString("id"))).findFirst().orElseThrow().getJSONObject("customHttpRequest");
    }

    static JSONObject input(int scenarioId, String step) {
        return JSON.parseObject(request(scenarioId, step).getJSONObject("requestBody").getString("data"));
    }

    static List<JSONObject> rows(int mockId) {
        var data = response(mockId).get("data");
        return (data instanceof JSONArray array ? array : ((JSONObject) data).getJSONArray("items"))
            .toJavaList(JSONObject.class);
    }

    String login(String username, String password) throws Exception {
        var request = new LoginReq();
        request.setUsername(username);
        request.setPassword(password);
        var data = call("POST", "/auth/login", null, request, 200, 0).getJSONObject("data");
        String token = data.getString("accessToken");
        assertFalse(token.isBlank());
        return token;
    }

    JSONObject call(String method, String route, String token, Object body, int status, int code) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + route)).timeout(Duration.ofSeconds(15));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        if (method.equals("POST")) request.header("Idempotency-Key", UUID.randomUUID().toString());
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(JSON.toJSONBytes(body)));
        var result = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        String label = method + " " + route.split("[?]")[0];
        assertEquals(status, result.statusCode(), label);
        assertTrue(result.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        var payload = JSON.parseObject(result.body());
        assertEquals(code, payload.get("code"), label);
        if (status >= 400) assertNull(payload.get("data"));
        Files.writeString(report, label + "\t" + status + "\t" + code + "\n",
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        return payload;
    }

    JSONObject get(String path) throws Exception {
        return call("GET", path, admin, null, 200, 0).getJSONObject("data");
    }

    List<JSONObject> list(String path) throws Exception {
        return call("GET", path, admin, null, 200, 0).getJSONArray("data").toJavaList(JSONObject.class);
    }

    JSONObject write(String method, String path, Object body) throws Exception {
        return call(method, path, admin, body, 200, 0);
    }

    static List<JSONObject> page(JSONObject result, int total, int count) {
        assertEquals(total, result.get("total"));
        var rows = result.getJSONArray("items").toJavaList(JSONObject.class);
        assertEquals(count, rows.size());
        return rows;
    }

    static void same(JSONObject expected, JSONObject actual, String... fields) {
        for (String field : fields) {
            assertTrue(expected.containsKey(field), "Unspecified fixture field " + field);
            assertTrue(actual.containsKey(field), "Missing response field " + field);
            assertEquals(expected.get(field), actual.get(field), field);
        }
    }

    static void time(JSONObject row, String field) {
        assertTrue(assertInstanceOf(Number.class, row.get(field), field).longValue() > 0, field);
    }
}
