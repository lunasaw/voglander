package io.github.lunasaw.voglander.web.api.auth;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.web.api.auth.vo.LoginReq;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real Spring HTTP stack and a private, disposable SQLite database. */
@DirtiesContext
class SessionLogoutHttpTest extends BaseAsyncTest {
    @TempDir static Path directory;
    private static final String PASSWORD = UUID.randomUUID().toString();
    private final HttpClient client = HttpClient.newHttpClient();
    @Autowired private JdbcTemplate db;
    @Autowired private UserService userService;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("sessions.db") + "?busy_timeout=10000");
        properties.add("voglander.bootstrap.admin-password", () -> PASSWORD);
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
    }

    @ParameterizedTest
    @ValueSource(strings = {"admin", "ordinary"})
    void logoutInvalidatesTheWholeSessionAndOnlyThatSession(String role) throws Exception {
        var contract = JSON.parseObject(new ClassPathResource("contracts/session-v1.json").getContentAsByteArray());
        var scenario = contract.getJSONObject("scenario");
        assertTrue(scenario.getJSONArray("roles").contains(role));
        String username = role.equals("admin") ? "admin" : "member-" + UUID.randomUUID();
        if (role.equals("ordinary")) {
            db.update("INSERT INTO tb_user(username, password, status) VALUES (?, ?, 1)", username, PasswordUtils.encode(PASSWORD));
        }
        try {
            var credentials = Map.of("username", username, "password", PASSWORD);
            var other = request("POST", "/auth/login", null, credentials, 200, 0).getString("accessToken");
            Map<String, String> tokens = new HashMap<>();
            for (var step : scenario.getJSONArray("steps").toJavaList(JSONObject.class)) {
                var labels = step.containsKey("bearerEach") ? step.getJSONArray("bearerEach").toJavaList(String.class)
                    : List.of(step.getString("bearer") == null ? "" : step.getString("bearer"));
                for (var label : labels) {
                    String token = tokens.get(label);
                    if (!label.isEmpty()) assertNotNull(token, label);
                    for (int i = 0; i < step.getIntValue("repeat", 1); i++) {
                        var data = request(step.getString("method"), step.getString("path"), token,
                            step.containsKey("body") ? credentials : null, step.getIntValue("http"), step.getIntValue("code"));
                        if (step.getBooleanValue("noData")) assertNull(data);
                        if (step.containsKey("data")) {
                            for (var field : step.getJSONObject("data").entrySet()) {
                                Object expected = field.getValue();
                                if (expected instanceof String variable && variable.endsWith(":string!")) {
                                    var value = data.get(field.getKey());
                                    assertTrue(value instanceof String text && !text.isBlank());
                                    tokens.put(variable.substring(1, 2), (String) value);
                                } else {
                                    assertEquals("$username".equals(expected) ? username : expected, data.get(field.getKey()));
                                }
                            }
                        }
                    }
                }
            }
            assertEquals(3, tokens.size());
            assertFalse(tokens.get("A").equals(tokens.get("B")));
            assertEquals(username, request("GET", "/user/info", other, null, 200, 0).getString("username"));
            request("GET", "/user/info", tokens.get("A"), null, 401, 600104);
            request("POST", "/auth/logout", other, null, 200, 0);
            request("POST", "/auth/logout", tokens.get("C"), null, 200, 0);
        } finally {
            if (role.equals("ordinary")) assertEquals(1, db.update("DELETE FROM tb_user WHERE username=?", username));
        }
    }

    @Test
    void loginRejectsDisabledUsersAfterPasswordVerification() throws Exception {
        String username = "disabled-" + UUID.randomUUID();
        var credentials = new LoginReq(username, PASSWORD);
        var wrongPassword = new LoginReq(username, UUID.randomUUID().toString());
        db.update("INSERT INTO tb_user(username, password, status) VALUES (?, ?, 1)",
            username, PasswordUtils.encode(PASSWORD));
        try {
            assertLoginRejected(wrongPassword, ServiceExceptionEnum.PASSWORD_ERROR);
            assertEquals(1, db.update("UPDATE tb_user SET status=0 WHERE username=?", username));
            assertTrue(userService.getUserByUsername(username) == null, "普通查询不应返回停用账号");
            assertLoginRejected(credentials, ServiceExceptionEnum.USER_DISABLED);
            assertLoginRejected(wrongPassword, ServiceExceptionEnum.PASSWORD_ERROR);
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_user WHERE username=? "
                + "AND status=0 AND last_login IS NULL AND extend IS NULL", Integer.class, username));
            assertEquals(1, db.update("DELETE FROM tb_user WHERE username=?", username));
            assertLoginRejected(credentials, ServiceExceptionEnum.USER_NOT_FOUND);
        } finally {
            db.update("DELETE FROM tb_user WHERE username=?", username);
        }
    }

    private void assertLoginRejected(LoginReq credentials, ServiceExceptionEnum error) throws Exception {
        var json = requestJson("POST", "/auth/login", null, credentials, 200, error.getCode());
        assertEquals(Set.of("code", "msg"), json.keySet());
        assertTrue(error.getMessage().equals(json.get("msg")), "登录拒绝提示与业务码不符");
    }

    @Test
    void refreshPreservesAccountErrorsAndRejectsRevokedCredentials() throws Exception {
        String username = "status-" + UUID.randomUUID();
        db.update("INSERT INTO tb_user(username, password, status) VALUES (?, ?, 1)",
            username, PasswordUtils.encode(PASSWORD));
        try {
            var credentials = Map.of("username", username, "password", PASSWORD);
            var live = request("POST", "/auth/login", null, credentials, 200, 0).getString("accessToken");
            var revoked = request("POST", "/auth/login", null, credentials, 200, 0).getString("accessToken");
            request("POST", "/auth/logout", revoked, null, 200, 0);
            assertEquals(1, db.update("UPDATE tb_user SET status=0 WHERE username=?", username));
            request("POST", "/auth/refresh", live, null, 200, 600103);
            request("POST", "/auth/refresh", revoked, null, 200, 500);
            assertEquals(1, db.update("DELETE FROM tb_user WHERE username=?", username));
            request("POST", "/auth/refresh", live, null, 200, 600101);
        } finally {
            db.update("DELETE FROM tb_user WHERE username=?", username);
        }
    }

    @Test
    void preUpgradeCredentialCanRefreshButCannotOutliveLogout() throws Exception {
        String legacy = JwtUtils.generateAccessToken(1L, "admin", null, Instant.now());
        assertFalse(JwtUtils.parseToken(legacy).containsKey("sid"));
        assertEquals("admin", request("GET", "/user/info", legacy, null, 200, 0).getString("username"));
        var child = request("POST", "/auth/refresh", legacy, null, 200, 0).getString("data");
        request("POST", "/auth/logout", child, null, 200, 0);
        request("GET", "/user/info", legacy, null, 401, 600104);
        request("POST", "/auth/refresh", legacy, null, 200, 500);
    }

    @Test
    void aFailedWriteMustNotAcknowledgeLogout() throws Exception {
        String username = "fault-" + UUID.randomUUID();
        db.update("INSERT INTO tb_user(username, password, status) VALUES (?, ?, 1)",
            username, PasswordUtils.encode(PASSWORD));
        try {
            var credentials = Map.of("username", username, "password", PASSWORD);
            String token = request("POST", "/auth/login", null, credentials, 200, 0).getString("accessToken");
            db.execute("CREATE TRIGGER reject_logout BEFORE UPDATE OF extend ON tb_user "
                + "BEGIN SELECT RAISE(ABORT, 'synthetic storage failure'); END");
            try {
                request("POST", "/auth/logout", token, null, 200, 500);
            } finally {
                db.execute("DROP TRIGGER reject_logout");
            }
            assertEquals(username, request("GET", "/user/info", token, null, 200, 0).getString("username"));
            request("POST", "/auth/logout", token, null, 200, 0);
            request("GET", "/user/info", token, null, 401, 600104);
        } finally {
            db.update("DELETE FROM tb_user WHERE username=?", username);
        }
    }

    @Test
    void concurrentLogoutsPreserveBothRevocationsAndUnrelatedMetadata() throws Exception {
        String username = "concurrent-" + UUID.randomUUID();
        db.update("INSERT INTO tb_user(username, password, status, extend) VALUES (?, ?, 1, ?)",
            username, PasswordUtils.encode(PASSWORD), "{\"other\":{\"value\":42,\"keep\":null}}");
        var executor = Executors.newFixedThreadPool(2);
        try {
            var credentials = Map.of("username", username, "password", PASSWORD);
            String first = request("POST", "/auth/login", null, credentials, 200, 0).getString("accessToken");
            String second = request("POST", "/auth/login", null, credentials, 200, 0).getString("accessToken");
            String refreshed = request("POST", "/auth/refresh", first, null, 200, 0).getString("data");
            var a = executor.submit(() -> request("POST", "/auth/logout", first, null, 200, 0));
            var b = executor.submit(() -> request("POST", "/auth/logout", second, null, 200, 0));
            a.get(15, TimeUnit.SECONDS);
            b.get(15, TimeUnit.SECONDS);
            for (var token : List.of(first, second, refreshed)) {
                request("GET", "/user/info", token, null, 401, 600104);
            }
            String saved = db.queryForObject("SELECT extend FROM tb_user WHERE username=?", String.class, username);
            var other = JSON.parseObject(saved).getJSONObject("other");
            assertEquals(42, other.get("value"));
            assertTrue(other.containsKey("keep"));
            assertFalse(saved.contains(first) || saved.contains(second) || saved.contains(refreshed));
        } finally {
            executor.shutdownNow();
            db.update("DELETE FROM tb_user WHERE username=?", username);
        }
    }

    private JSONObject request(String method, String path, String bearer, Map<String, String> body,
                               int http, int code) throws Exception {
        return requestJson(method, path, bearer, body, http, code).getJSONObject("data");
    }

    private JSONObject requestJson(String method, String path, String bearer, Object body,
                                   int http, int code) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(40)).header("Content-Type", "application/json");
        if (bearer != null) builder.header("Authorization", "Bearer " + bearer);
        var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(JSON.toJSONString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(http, response.statusCode(), path);
        var json = JSON.parseObject(response.body());
        assertEquals(code, json.get("code"), path);
        if (code != 0) assertFalse(json.containsKey("data"), path);
        return json;
    }
}
