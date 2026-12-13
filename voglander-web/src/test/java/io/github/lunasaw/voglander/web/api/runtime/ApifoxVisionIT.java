package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.client.domain.image.ImagePromoteCommand;
import io.github.lunasaw.voglander.client.domain.image.ImageStageCommand;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.repository.vision.VisionEventStore;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Real HTTP, service, repository and storage. Only the separate synthetic media worker is substituted. */
@SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "voglander.task.enabled=true", "voglander.task.runtime-enabled=false",
        "voglander.vision.enabled=true", "voglander.vision.fixture-tasks-enabled=true"
    })
class ApifoxVisionIT extends PairedHttpSupport {
    private static final String ROOT = "/api/v1/synthetic-vision";
    private static final String TASKS = ROOT + "/tasks";
    private static final String VISION = "pair:vision:";
    private static final String SECRET = UUID.randomUUID().toString();
    @Autowired VisionEventStore store;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ImageStorageService storage;
    @Autowired ImageProperties image;

    @DynamicPropertySource
    static void workerProperties(DynamicPropertyRegistry registry) throws Exception {
        var channel = new ContractHttp(0).expected(VISION + "availableChannels").getJSONArray("data").getJSONObject(0);
        registry.add("voglander.vision.internal-token", () -> SECRET);
        registry.add("voglander.vision.fixture-bindings", () -> "north=" + channel.getString("deviceId")
            + ":" + channel.getString("channelId"));
    }

    @Test
    void rejectsNonAdmin() throws Exception {
        http.exact(VISION + "denied", "GET", TASKS, member, null);
    }

    @Test
    void rejectsInvalidInputs() throws Exception {
        http.exact(VISION + "missingSetting", "POST", ROOT + "/setting", admin, Map.of());
        http.exact(VISION + "invalidSubject", "POST", ROOT + "/face/search", admin, Map.of("subject", "invalid"));
        http.exact(VISION + "invalidSearch", "POST", ROOT + "/online", admin, Map.of());
        http.exact(VISION + "invalidCursor", "GET", ROOT + "/events?before=0", admin, null);
        http.exact(VISION + "missingTask", "GET", TASKS + "/missing", admin, null);
        var body = http.conditions(VISION + "created", "template", "detector");
        body.put("channelIds", List.of("invalid"));
        var status = count("SELECT COUNT(*) FROM tb_biz_task");
        http.matches(http.send(VISION + "invalidTask", "POST", TASKS, admin, body, UUID.randomUUID().toString()));
        assertEquals(status, count("SELECT COUNT(*) FROM tb_biz_task"));
    }

    @Test
    void readsStoredJpeg() throws Exception {
        var key = VISION + "jpeg";
        var expected = http.binary(key, "image/jpeg");
        String id = data("events").getJSONObject(0).getString("still");
        assertTrue(id.matches("[0-9a-f]{32}[.]jpg"));
        var staged = storage.stage(new ImageStageCommand(id, image.getStorage().getWorkerNode(), 1024 * 1024),
            new ByteArrayInputStream(expected));
        try {
            storage.promote(new ImagePromoteCommand(staged.stagingKey(), "images/vision/" + id));
            var result = http.send(key, "GET", ROOT + "/evidence/" + id, admin, null, null);
            http.checkBytes(result, "image/jpeg", expected);
            assertEquals(true, result.trace().get("noStore"));
        } finally {
            storage.discardStaged(staged.stagingKey());
            storage.delete("images/vision/" + id);
        }
    }

    @Test
    void provisionAndToggleAnalysis() throws Exception {
        try (var worker = new ContractVisionWorker(http, SECRET)) {
            worker.expect("preview:547581526", "POST", "/task-fixture/provision", Map.of());
            http.exact("preview:547581526", "POST", TASKS + "/fixture", admin, null);
            worker.verify();
            for (boolean enabled : List.of(false, true)) {
                var body = Map.of("enabled", enabled);
                forward(worker, VISION + "toggle", "POST", "/setting", body, body);
                var snapshot = forward(worker, VISION + (enabled ? "workspace" : "workspaceOff"),
                    "GET", "/workspace", null, null).getJSONObject("data");
                assertEquals(enabled, snapshot.get("enabled"));
            }
            forward(worker, "preview:547581521", "GET", "/events?before=100", null, null);
        }
    }

    @Test
    void workspaceStorageUsesConfiguredCase() throws Exception {
        var config = image.getStorage();
        String previous = config.getProvider();
        assertEquals("LOCAL", previous);
        try (var worker = new ContractVisionWorker(http, SECRET)) {
            forward(worker, VISION + "workspace", "GET", "/workspace", null, null);
            // LocalImageStorageCondition accepts both cases. Test the original preview under its own configuration.
            config.setProvider("local");
            forward(worker, "preview:547581469", "GET", "/workspace", null, null);
        } finally {
            config.setProvider(previous);
        }
    }

    @Test
    void faceWorkerUnavailable() throws Exception {
        try (var worker = new ContractVisionWorker(http, SECRET)) {
            String path = "/face/" + http.expected("preview:547581467").getJSONObject("data").get("id");
            var key = VISION + "workerUnavailable";
            worker.unavailable(key, path);
            var reply = http.send(key, "GET", ROOT + path, admin, null, null);
            worker.verify();
            assertTrue(reply.json().equals(http.expected(key)), "Worker error code and message");
            http.matches(reply);
        }
    }

    @Test
    void preparedFaceSearchAndPreview() throws Exception {
        try (var worker = new ContractVisionWorker(http, SECRET)) {
            var source = forward(worker, VISION + "actors", "GET", "/face", null, null).getJSONObject("data");
            var prepared = forward(worker, VISION + "prepared", "POST", "/face/prepare", null, Map.of()).getJSONObject("data");
            assertEquals(source.get("actors"), prepared.get("actors"));
            assertEquals(prepared, forward(worker, VISION + "prepared", "POST", "/face/prepare", Map.of(), Map.of())
                .getJSONObject("data"));
            var subject = http.expected("preview:547581468").getJSONObject("data").getString("subject");
            assertTrue(prepared.getJSONArray("actors").toJavaList(JSONObject.class)
                .stream().anyMatch(actor -> subject.equals(actor.get("id"))));
            var body = Map.of("subject", subject);
            var id = forward(worker, "preview:547581467", "POST", "/face/search", body, body)
                .getJSONObject("data").getString("id");
            String path = "/face/" + id;
            var run = forward(worker, "preview:547581468", "GET", path, null, null).getJSONObject("data");
            assertEquals(id, run.get("id"));
            assertEquals(subject, run.get("subject"));
            var camera = run.getJSONArray("events").getJSONObject(0).getString("camera");
            var offer = Map.of("sdp", http.expected(VISION + "faceOffer").getJSONObject("data").getString("sdp"));
            forward(worker, VISION + "faceOffer", "POST", path + "/live/" + camera, offer, offer);
        }
    }

    @Test
    void onlineAndArchiveSearch() throws Exception {
        try (var worker = new ContractVisionWorker(http, SECRET)) {
            forward(worker, VISION + "offlineEmpty", "GET", "/offline", null, null);
            forward(worker, "preview:547581523", "GET", "/online", null, null);
            var offline = search(worker, "/offline", "preview:547581471", "preview:547581524");
            var previous = forward(worker, VISION + "offlineList", "GET", "/offline", null, null);
            assertEquals(offline, previous.getJSONArray("data").getJSONObject(0));
            var online = search(worker, "/online", "preview:547581472", "preview:547581473");
            var latest = forward(worker, VISION + "onlineList", "GET", "/online", null, null);
            assertEquals(online, latest.getJSONArray("data").getJSONObject(0));
            search(worker, "/online", VISION + "scanStart", VISION + "scanFailed");
        }
    }

    private JSONObject search(ContractVisionWorker worker, String path, String create, String detail) throws Exception {
        var reference = http.expected(detail).getJSONObject("data");
        var request = new JSONObject();
        request.put("role", reference.get("role"));
        for (var field : List.of("begin", "end")) {
            if (reference.get(field) != null) request.put(field, reference.getDouble(field));
        }
        var incoming = create.startsWith("preview:") ? http.cases.body(create) : request;
        var id = forward(worker, create, "POST", path, incoming, JSON.parseObject(request.toJSONString()))
            .getJSONObject("data").getString("id");
        var after = forward(worker, detail, "GET", path + "/" + id, null, null).getJSONObject("data");
        assertEquals(id, after.get("id"));
        assertEquals(request.get("role"), after.get("role"));
        assertEquals(after.getIntValue("planned"), after.getIntValue("done"));
        return after;
    }

    private JSONObject forward(ContractVisionWorker worker, String key, String method, String path,
                               Object request, Map<String, ?> expectedOutbound) throws Exception {
        worker.expect(key, method, path, expectedOutbound);
        var reply = http.send(key, method, ROOT + path, admin, request, null);
        worker.verify();
        var result = http.envelope(reply);
        var reference = http.expected(key);
        assertEquals(reference.get("data"), result.get("data"), key);
        if (reference.containsKey("msg")) {
            assertEquals(reference, result, key);
            reply.trace().put("check", "exact");
        } else {
            reply.trace().put("check", "code-and-data");
        }
        return result;
    }

    @Test
    void registeredChannels() throws Exception {
        http.exact(VISION + "onvif", "GET", TASKS + "/onvif-person/state", admin, null);
        http.exact(VISION + "channels", "GET", TASKS + "/channels", admin, null);
        var camera = data("availableChannels").getJSONObject(0);
        var deviceId = camera.getString("deviceId");
        assertEquals(1, jdbc.update("""
            INSERT INTO tb_device(device_id,ip,port,server_ip)
            VALUES(?, '127.0.0.1', 1, '127.0.0.1')
            """, deviceId));
        try {
            assertEquals(1, jdbc.update("INSERT INTO tb_device_channel(device_id,channel_id,name) VALUES(?,?,?)",
                deviceId, camera.get("channelId"), camera.get("name")));
            http.exact(VISION + "availableChannels", "GET", TASKS + "/channels", admin, null);
        } finally {
            jdbc.update("DELETE FROM tb_device_channel WHERE device_id=?", deviceId);
            jdbc.update("DELETE FROM tb_device WHERE device_id=?", deviceId);
        }
    }

    @Test
    void createReadStopAndRead() throws Exception {
        http.exact(VISION + "empty", "GET", TASKS, admin, null);
        String key = http.cases.header(VISION + "created", "Idempotency-Key");
        String id = createTask(key);
        try {
            assertEquals(id, createTask(key));
            var detail = TASKS + "/" + id;
            var listed = read("taskList", "GET", TASKS, id).getJSONObject("data");
            assertEquals(1, listed.getIntValue("total"));
            assertEquals(listed.getJSONArray("items").getJSONObject(0), read("taskDetail", "GET", detail, id).get("data"));
            http.exact(VISION + "eventsEmpty", "GET", detail + "/events", admin, null);
            http.exact(VISION + "pageEmpty", "GET", detail + "/event-page?size=200", admin, null);
            http.exact("preview:547581530", "GET", detail + "/rounds?size=200", admin, null);
            var stopping = read("stopping", "POST", detail + "/stop", id).getJSONObject("data");
            assertEquals(stopping, read("afterStop", "GET", detail, id).get("data"));
            assertEquals(stopping, read("stoppingList", "GET", TASKS, id)
                .getJSONObject("data").getJSONArray("items").getJSONObject(0));
        } finally {
            cleanup(id);
        }
    }

    @Test
    void cancelWithEmptyObject() throws Exception {
        String id = createTask(UUID.randomUUID().toString());
        try {
            var detail = TASKS + "/" + id;
            var stopping = http.json(VISION + "stopping", "POST", detail + "/stop", admin, Map.of());
            assertEquals(projected("stopping", id), stopping);
            assertEquals(stopping.get("data"), read("afterStop", "GET", detail, id).get("data"));
        } finally {
            cleanup(id);
        }
    }

    @Test
    void chronologicalEventsAndBackwardCursor() throws Exception {
        String id = createTask(UUID.randomUUID().toString());
        try {
            var rows = projected("events", id).getJSONArray("data");
            var execution = rows.getJSONObject(0).getString("executionId");
            var batch = http.expected(VISION + "batch").getJSONObject("data");
            var entries = rows.toJavaList(JSONObject.class).stream().map(row -> {
                assertEquals(execution, row.get("executionId"));
                return new VisionEventStore.Row(row.getString("eventId"), Instant.parse(row.getString("occurredAt")).toEpochMilli(),
                    row.toJSONString(JSONWriter.Feature.WriteNulls));
            }).toList();
            // The disabled scheduler never finishes a job. Seed a historical observation and its matching summary,
            // then exercise the real service's list, detail, batch, paging and preview reads.
            new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
                store.complete(id, execution, batch.toJSONString(JSONWriter.Feature.WriteNulls), entries);
                assertEquals(1, jdbc.update("""
                    UPDATE tb_biz_task SET progress_current=1, progress_total=1, success_count=1,
                        last_execution_id=?, result_summary=? WHERE task_id=?
                    """, execution, batch.getJSONObject("summary").toJSONString(), id));
            });
            http.measure("syntheticObservations", entries.size());
            var detail = TASKS + "/" + id;
            var summary = read("observedDetail", "GET", detail, id).getJSONObject("data");
            assertEquals(execution, summary.get("lastExecutionId"));
            var pageOfTasks = read("observedList", "GET", TASKS, id).getJSONObject("data");
            assertEquals(summary, pageOfTasks.getJSONArray("items").getJSONObject(0));
            http.exact(VISION + "batch", "GET", detail + "/batch/" + execution, admin, null);
            var all = read("events", "GET", detail + "/events?size=200", id).getJSONArray("data");
            var full = read("fullPage", "GET", detail + "/event-page?size=200", id).getJSONObject("data");
            assertEquals(List.of(all.get(1), all.get(0)), full.get("items"));
            assertNull(full.get("before"));
            String page = detail + "/event-page?size=1";
            var recent = read("recent", "GET", page, id).getJSONObject("data");
            assertEquals(all.getJSONObject(1), recent.getJSONArray("items").getJSONObject(0));
            assertEquals(all.getJSONObject(1).getString("eventId"), recent.get("before"));
            var previous = read("older", "GET", page + "&before=" + recent.get("before"), id).getJSONObject("data");
            assertEquals(all.getJSONObject(0), previous.getJSONArray("items").getJSONObject(0));
            assertTrue(previous.containsKey("before") && previous.get("before") == null);
            var expanded = read("older", "GET", detail + "/event-page?size=200&before=" + recent.get("before"), id);
            assertEquals(previous, expanded.getJSONObject("data"));
            try (var worker = new ContractVisionWorker(http, SECRET)) {
                var offer = http.expected(VISION + "offer").getJSONObject("data").getString("sdp");
                var unit = batch.getJSONArray("results").getJSONObject(0).getString("unitId");
                worker.expect(VISION + "offer", "POST", "/task-fixture/preview", Map.of("unitId", unit, "sdp", offer));
                http.exact(VISION + "offer", "POST", detail + "/events/" + all.getJSONObject(0).get("eventId")
                    + "/preview", admin, Map.of("sdp", offer));
                worker.verify();
            }
        } finally {
            cleanup(id);
        }
    }

    private String createTask(String key) throws Exception {
        var body = http.conditions(VISION + "created", "template", "detector");
        var reply = http.send(VISION + "created", "POST", TASKS, admin, body, key);
        var result = http.envelope(reply);
        var id = result.getJSONObject("data").getString("id");
        assertTrue(id.matches("btask_[0-9a-f]{32}"));
        assertEquals(projected("created", id), result);
        http.cases.bind(http.expected(VISION + "created").getJSONObject("data").getString("id"), id);
        return id;
    }

    private void cleanup(String id) {
        for (String table : List.of("tb_vision_observation", "tb_vision_task_batch", "tb_biz_task_event",
            "tb_biz_task_execution", "tb_biz_task")) {
            jdbc.update("DELETE FROM " + table + " WHERE task_id=?", id);
        }
    }

    private JSONArray data(String key) {
        return http.expected(VISION + key).getJSONArray("data");
    }

    private JSONObject read(String key, String method, String path, String id) throws Exception {
        var result = http.json(VISION + key, method, path, admin, null);
        assertEquals(projected(key, id), result, key);
        return result;
    }

    private JSONObject projected(String key, String id) {
        var source = http.expected(VISION + key);
        var fixtureId = http.expected(VISION + "created").getJSONObject("data").getString("id");
        assertTrue(fixtureId.matches("btask_[0-9a-f]{32}"));
        var text = source.toJSONString(JSONWriter.Feature.WriteNulls);
        assertTrue(text.contains("\"" + fixtureId + "\""));
        return JSON.parseObject(text.replace("\"" + fixtureId + "\"", "\"" + id + "\""));
    }
}
