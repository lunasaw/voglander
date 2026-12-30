package io.github.lunasaw.voglander.service.task;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Exercises real logins, HTTP access decisions, scheduled inference and evidence on a private loopback stack. */
@EnabledIfEnvironmentVariable(named = "VOG_TEST_MPS_CHAIN", matches = "true")
@SpringBootTest(classes = {ApplicationWeb.class, VisionMpsFixture.Config.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "voglander.vision-runtime.trial.empty-jpeg=${ABSENT_JPEG:}",
        "voglander.vision-runtime.trial.person-jpeg=${PERSON_JPEG:}"
    })
class VisionPipelineMpsChainTest extends VisionMpsFixture {
    private static final String TEMPLATES = "/api/v1/vision/pipeline-templates";
    private static final String TASKS = "/api/v1/vision/pipeline-tasks";
    private static final long REVIEWER = ACTOR + 1;
    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
        .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    @LocalServerPort int port;
    private String admin;
    private String operator;
    private String reviewer;
    private String grants;
    private JSONObject source;

    private String installAndGrant() throws Exception {
        var camera = prepareCamera();
        db.update("INSERT INTO tb_user(id,username,password) VALUES (?,?,?)", REVIEWER, "mps-reviewer", UUID.randomUUID().toString());
        admin = login("admin");
        operator = login("mps-observer");
        reviewer = login("mps-reviewer");
        assertTrue(menu(admin));
        assertFalse(menu(operator));
        assertFalse(menu(reviewer));
        call(null, "GET", TEMPLATES, null, 401);
        call(operator, "POST", TEMPLATES + "/publish", null, 403);
        var published = post(admin, TEMPLATES + "/publish", null);
        var release = published.getString("releaseId");
        assertNotNull(release);
        assertEquals(5, published.getInteger("intervalSeconds"));
        assertEquals(release, post(admin, TEMPLATES + "/publish", null).getString("releaseId"));
        grants = TEMPLATES + "/" + release + "/grants";
        source = JSONObject.of("releaseId", release, "deviceId", camera.getString("deviceId"),
            "channelId", camera.getString("channelId"));
        grant(ACTOR, true, false);
        grant(REVIEWER, false, true);
        assertTrue(menu(operator));
        assertTrue(menu(reviewer));
        assertEquals(2, get(admin, grants).getJSONArray("data").size());
        assertEquals(1, get(operator, TEMPLATES + "/" + release + "/channels").getJSONArray("data").size());
        return release;
    }

    @Test
    void publishOperateAndReview() throws Exception {
        var release = installAndGrant();
        call(reviewer, "POST", TASKS, JSONObject.of("releaseId", release, "deviceId", source.getString("deviceId"),
            "channelId", source.getString("channelId"), "idempotencyKey", UUID.randomUUID().toString()), 403);
        call(reviewer, "POST", TASKS + "/preview", source, 403);
        var preview = post(operator, TASKS + "/preview", source);
        assertTrue(preview.getBoolean("hasPerson"));
        assertNotNull(ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(preview.getString("imageBase64")))));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_pipeline_task", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_image_asset WHERE owner_type='VISION_PIPELINE'", Integer.class));

        var request = new JSONObject(source);
        request.put("idempotencyKey", UUID.randomUUID().toString());
        taskId = post(operator, TASKS, request).getString("taskId");
        assertNotNull(taskId);
        assertEquals(taskId, post(operator, TASKS, request).getString("taskId"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_vision_pipeline_task", Integer.class));
        call(reviewer, "POST", control(), JSONObject.of("action", "STOP"), 403);
        awaitPresence(true, 2);
        assertEquals(0, events().getInteger("total"));
        switchWhilePaused(false);
        awaitPresence(false, 2);
        assertEquals(1, events().getInteger("total"));
        switchWhilePaused(true);
        awaitPresence(true, 1);
        post(operator, control(), JSONObject.of("action", "STOP"));
        await().atMost(Duration.ofSeconds(30)).until(() -> "STOPPED".equals(task(reviewer).getString("status")));
        verifyEvidence();
        grant(ACTOR, false, false);
        assertFalse(menu(operator));
        call(operator, "POST", TASKS, request, 403);
        assertEquals(0, get(admin, grants).getJSONArray("data").size());
        verifyAcceleration(6); // Preview and at least five real predictions.
    }

    @Test
    void upgradeWhileCapturing() throws Exception {
        var first = installAndGrant();
        var start = new JSONObject(source);
        start.put("idempotencyKey", UUID.randomUUID().toString());
        taskId = post(operator, TASKS, start).getString("taskId");
        awaitPresence(true, 1);
        switchWhilePaused(false);
        awaitPresence(false, 1);
        await().atMost(Duration.ofSeconds(40)).until(() -> {
            var items = events().getJSONArray("items");
            return items.size() == 1 && "READY".equals(items.getJSONObject(0).getString("evidenceStatus"));
        });
        var event = events().getJSONArray("items").getJSONObject(0);
        var original = TASKS + "/" + taskId + "/events/" + event.getString("eventId") + "/original";
        var before = request(reviewer, "GET", original, null);
        assertEquals(200, before.statusCode());
        var name = task(operator).getString("templateName");

        var second = trialAndPublish(first);
        assertNotEquals(first, second);
        assertEquals(second, post(admin, TEMPLATES + "/publish", null).getString("releaseId"));
        assertTrue(get(admin, TEMPLATES + "/" + second + "/grants").getJSONArray("data").isEmpty());
        long atPublish = frames();
        await().atMost(Duration.ofSeconds(30)).until(() -> frames() > atPublish);
        assertEquals(first, task(operator).getString("releaseId"));
        assertEquals(name, task(operator).getString("templateName"));
        assertEquals(event, events().getJSONArray("items").getJSONObject(0));
        var after = request(reviewer, "GET", original, null);
        assertEquals(200, after.statusCode());
        assertArrayEquals(before.body(), after.body());
        assertEquals(taskId, post(operator, TASKS, start).getString("taskId"));
        var fresh = new JSONObject(start);
        fresh.put("idempotencyKey", UUID.randomUUID().toString());
        call(operator, "POST", TASKS, fresh, 403);
        fresh.put("releaseId", second);
        call(operator, "POST", TASKS, fresh, 403);
        switchWhilePaused(true);
        awaitPresence(true, 1);
        post(operator, control(), JSONObject.of("action", "STOP"));
        await().atMost(Duration.ofSeconds(30)).until(() -> "STOPPED".equals(task(reviewer).getString("status")));
        verifyEvidence();
        grant(ACTOR, false, false);
        assertFalse(menu(operator));
        call(operator, "POST", TASKS, start, 403);
        assertTrue(get(admin, grants).getJSONArray("data").isEmpty());
        verifyAcceleration(7); // Three trial observations plus at least four scheduled frames.
    }

    private String trialAndPublish(String first) throws Exception {
        String drafts = TEMPLATES + "/drafts";
        var draft = post(admin, drafts, JSONObject.of("sourceReleaseId", first, "mode", "UPGRADE",
            "idempotencyKey", UUID.randomUUID().toString()));
        String path = drafts + "/" + draft.getString("draftId");
        var saved = post(admin, path + "/save", JSONObject.of("expectedVersion", draft.getInteger("version"),
            "templateName", "入口人员检测", "confidenceMin", 0.75));
        var valid = post(admin, path + "/validate", JSONObject.of("expectedVersion", saved.getInteger("version")));
        var tested = post(admin, path + "/trial", JSONObject.of("expectedVersion", valid.getInteger("version")));
        assertEquals("TESTED", tested.getString("state"));
        var trial = tested.getJSONObject("trial");
        assertTrue(trial.getBoolean("passed"));
        assertEquals(List.of("APPEARED", "LEFT"), trial.getJSONArray("events"));
        assertEquals(1, events().getInteger("total"));
        var publication = JSONObject.of("expectedVersion", tested.getInteger("version"));
        var published = post(admin, path + "/publish", publication);
        assertEquals(published, post(admin, path + "/publish", publication));
        assertEquals(published, get(admin, path + "/detail").getJSONObject("data"));
        assertEquals(2, published.getInteger("revision"));
        assertEquals("PUBLISHED", published.getString("state"));
        return published.getString("publishedReleaseId");
    }

    private void verifyAcceleration(int minimum) throws Exception {
        var observed = Files.readAllLines(RUN.resolve("mps.jsonl"));
        assertTrue(observed.size() >= minimum, "missing MPS predictions");
        for (var line : observed) {
            var frame = JSON.parseObject(line);
            assertEquals("mps", frame.getString("weights"));
            assertEquals("mps", frame.getString("predictor"));
            assertTrue(frame.getLongValue("mpsBytes") > 0);
            assertEquals("0", frame.getString("fallback"));
        }
    }

    private void verifyEvidence() throws Exception {
        String path = TASKS + "/" + taskId + "/events";
        await().atMost(Duration.ofSeconds(40)).until(() -> db.queryForObject("""
            SELECT COUNT(*) FROM tb_vision_asset_retention_request r JOIN tb_vision_plugin_event e ON e.event_id=r.event_id
            WHERE e.task_id=? AND r.status='SUCCEEDED'
            """, Integer.class, taskId) == 2);
        assertFalse(task(operator).containsKey("latestEvent"));
        var page = events();
        assertEquals(2, page.getInteger("total"));
        var rows = page.getJSONArray("items");
        assertEquals(2, rows.size());
        assertEquals(rows.getJSONObject(0), task(reviewer).getJSONObject("latestEvent"));
        assertTrue(rows.getJSONObject(0).getLongValue("observedTime") > rows.getJSONObject(1).getLongValue("observedTime"));
        assertNotEquals(rows.getJSONObject(0).getString("eventId"), rows.getJSONObject(1).getString("eventId"));
        call(operator, "GET", path, null, 403);
        assertEquals(page, get(admin, path).getJSONObject("data"));
        String original = null;
        for (int index = 0; index < 2; index++) {
            var event = rows.getJSONObject(index);
            assertEquals(taskId, event.getString("taskId"));
            assertEquals(index == 1, event.getBoolean("beforeHasPerson"));
            assertEquals(index == 0, event.getBoolean("afterHasPerson"));
            assertEquals("READY", event.getString("evidenceStatus"));
            original = path + "/" + event.getString("eventId") + "/original";
            var response = request(reviewer, "GET", original, null);
            var adminImage = request(admin, "GET", original, null);
            assertEquals(200, adminImage.statusCode());
            assertArrayEquals(response.body(), adminImage.body());
            assertEquals(200, response.statusCode());
            assertEquals("image/jpeg", response.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertNotNull(ImageIO.read(new ByteArrayInputStream(response.body())));
            String checksum = db.queryForObject("""
                SELECT a.checksum FROM tb_image_asset a
                JOIN tb_vision_asset_retention_request r ON r.asset_id=a.asset_id AND r.task_id=a.owner_id
                WHERE r.task_id=? AND r.event_id=? AND a.retention_policy='EVENT_EVIDENCE'
                """, String.class, taskId, event.getString("eventId"));
            assertEquals(checksum, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(response.body())));
            call(operator, "GET", original, null, 403);
        }
        grant(REVIEWER, false, false);
        assertFalse(menu(reviewer));
        call(reviewer, "GET", path, null, 403);
        call(reviewer, "GET", original, null, 403);
    }

    private void switchWhilePaused(boolean present) throws Exception {
        post(operator, control(), JSONObject.of("action", "PAUSE"));
        await().atMost(Duration.ofSeconds(10)).until(() -> "PAUSED".equals(task(operator).getString("status")));
        switchMaterial(present);
        var seq = frames();
        await().during(Duration.ofSeconds(6)).atMost(Duration.ofSeconds(12)).until(() -> frames() == seq);
        post(operator, control(), JSONObject.of("action", "RESUME"));
    }

    private void awaitPresence(boolean expected, int samples) {
        await().atMost(Duration.ofSeconds(70)).until(() -> Boolean.valueOf(expected).equals(task(operator).getBoolean("hasPerson")));
        long target = frames() + samples - 1;
        await().atMost(Duration.ofSeconds(30)).until(() -> frames() >= target);
    }

    private long frames() {
        return db.queryForObject("SELECT last_frame_seq FROM tb_vision_pipeline_task WHERE task_id=?", Long.class, taskId);
    }

    private String control() { return TASKS + "/" + taskId + "/control"; }

    private JSONObject events() throws Exception {
        return get(reviewer, TASKS + "/" + taskId + "/events").getJSONObject("data");
    }

    private JSONObject task(String token) throws Exception {
        var page = get(token, TASKS).getJSONObject("data");
        assertEquals(1, page.getInteger("total"));
        var task = page.getJSONArray("items").getJSONObject(0);
        assertEquals(taskId, task.getString("taskId"));
        return task;
    }

    private void grant(long id, boolean use, boolean review) throws Exception {
        post(admin, grants, JSONObject.of("userId", String.valueOf(id), "deviceId", source.getString("deviceId"),
            "channelId", source.getString("channelId"), "canUse", use, "canReview", review));
    }

    private boolean menu(String token) throws Exception {
        return get(token, "/system/menu/permissions").getJSONArray("data").toJSONString().contains("/vision/pipeline");
    }

    private String login(String user) throws Exception {
        var password = UUID.randomUUID().toString();
        assertEquals(1, db.update("UPDATE tb_user SET password=? WHERE username=?", PasswordUtils.encode(password), user));
        var token = post(null, "/auth/login", JSONObject.of("username", user, "password", password)).getString("accessToken");
        assertNotNull(token);
        return token;
    }

    private JSONObject post(String token, String path, JSONObject body) throws Exception {
        return call(token, "POST", path, body, 200).getJSONObject("data");
    }

    private JSONObject get(String token, String path) throws Exception {
        return call(token, "GET", path, null, 200);
    }

    private JSONObject call(String token, String method, String path, JSONObject body, int status) throws Exception {
        var response = request(token, method, path, body);
        assertEquals(status, response.statusCode(), method + " " + path);
        var envelope = JSON.parseObject(response.body());
        assertEquals(status == 200 ? 0 : status, envelope.getInteger("code"), method + " " + path);
        if (status != 200) assertFalse(envelope.containsKey("data"));
        return envelope;
    }

    private HttpResponse<byte[]> request(String token, String method, String path, JSONObject body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(path.endsWith("/trial") ? 210 : 75)).header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() :
            HttpRequest.BodyPublishers.ofByteArray(JSON.toJSONBytes(body)));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (path.startsWith("/api/v1/vision/")) {
            assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"), path);
        }
        return response;
    }
}
