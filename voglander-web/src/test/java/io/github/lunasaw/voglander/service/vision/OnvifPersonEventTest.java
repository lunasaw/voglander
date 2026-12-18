package io.github.lunasaw.voglander.service.vision;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;

import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.domain.task.TaskCompletionContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.repository.vision.VisionEventStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

class OnvifPersonEventTest {
    @TempDir Path temp;

    @Test void detectionFromEnrolledPortPersistsOneEvidenceEventInSQLite() throws Exception {
        var ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + temp.resolve("onvif-person.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.11-vision-task-events.sql")).execute(ds);
        var jdbc = new JdbcTemplate(ds);
        var store = new VisionEventStore(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var completion = new VisionTaskCompletion(store);
        var jpeg = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(80, 60, BufferedImage.TYPE_INT_RGB), "jpg", jpeg);
        var bytes = jpeg.toByteArray();
        var now = Instant.now();
        var closed = new AtomicBoolean();
        var received = new AtomicReference<byte[]>();
        var captureHeader = new AtomicReference<String>();
        var device = "68904cb2-a506-4207-ab87-c087120cbde2";
        var onvif = new OnvifPersonSource() {
            @Override public void validate(String id) { assertEquals(device, id); }
            @Override public SnapshotContent capture(String id) {
                assertEquals(device, id);
                return new SnapshotContent(new ByteArrayInputStream(bytes), bytes.length, now, () -> closed.set(true));
            }
        };
        var token = "abcdefghijklmnopqrstuvwxzy1234567890";
        var worker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        worker.createContext("/task-fixture/onvif-person", request -> {
            if (!token.equals(request.getRequestHeaders().getFirst("X-Vision-Token"))) {
                request.sendResponseHeaders(403, -1);
                request.close();
                return;
            }
            received.set(request.getRequestBody().readAllBytes());
            captureHeader.set(request.getRequestHeaders().getFirst("X-Captured-At"));
            var response = """
                {"samples":[{"verdict":"HIT","occurredAt":"%s","box":{"x":10,"y":20,"width":20,"height":30},
                "still":"0123456789abcdef0123456789abcdef.jpg","clipOffsetMs":0,"score":0.8}]}
                """.formatted(now).getBytes(StandardCharsets.UTF_8);
            request.sendResponseHeaders(200, response.length);
            try (var out = request.getResponseBody()) { out.write(response); }
        });
        worker.start();
        try {
            var adapter = new LoopbackVisionTaskInput(token, null, null,
                new DevicePositionQueryManager(new DevicePositionQueryStore(jdbc)), FixtureBindings.parse(""), "UNKNOWN",
                onvif, URI.create("http://127.0.0.1:" + worker.getAddress().getPort() + "/task-fixture/"));
            var handler = new VisionTaskHandler(adapter, completion);
            var execution = new LongTaskContext() {
                @Override public String taskId() { return "task-one"; }
                @Override public String executionId() { return "run-one"; }
                @Override public int attempt() { return 1; }
                @Override public boolean heartbeat() { return true; }
                @Override public void reportProgress(long current, long total, String message) {}
                @Override public TaskCancellationToken cancellationToken() {
                    return new TaskCancellationToken() {
                        @Override public boolean isCancellationRequested() { return false; }
                        @Override public void throwIfCancellationRequested() {}
                    };
                }
            };
            var payload = JSONObject.of("template", "SINGLE_LIVE", "detector", "PERSON", "payloadVersion", 1,
                "onvifDeviceId", device);
            var result = handler.execute(execution, payload);
            assertArrayEquals(bytes, received.get());
            assertEquals(now.toString(), captureHeader.get());
            assertTrue(closed.get());
            assertEquals(1, result.resultSummary().getIntValue("hits"));
            tx.executeWithoutResult(t -> completion.complete(
                new TaskCompletionContext("task-one", "run-one", 1), result.completionData()));
            var events = store.events("task-one", 0, 2);
            assertEquals(1, events.size());
            var event = JSONObject.parseObject(events.get(0).eventJson());
            assertEquals("onvif-" + device, event.getString("deviceId"));
            assertEquals("PERSON", event.getString("detector"));
            assertEquals("0123456789abcdef0123456789abcdef.jpg", event.getString("still"));
            assertNull(event.get("clip"));
            assertEquals(20, event.getJSONObject("box").getIntValue("width"));
            assertEquals(now.toEpochMilli(), events.get(0).occurredMs());
        } finally {
            worker.stop(0);
        }
    }

    @Test
    void loopbackUsesBothCutoffsAndOnlyValidCoordinates() {
        try (var source = new org.springframework.jdbc.datasource.SingleConnectionDataSource("jdbc:sqlite::memory:", true)) {
            new ResourceDatabasePopulator(new org.springframework.core.io.ClassPathResource("db/voglander-sqlite.sql")).execute(source);
            verifyPositions(new JdbcTemplate(source));
        }
    }

    public static void verifyPositions(JdbcTemplate jdbc) {
        var input = new LoopbackVisionTaskInput("x".repeat(32), null, null,
                new DevicePositionQueryManager(new DevicePositionQueryStore(jdbc)), FixtureBindings.parse(""), "gcj02", null);
        var work = new VisionTaskInput.Work("unit", "position-fixture", "main");
        var time = java.time.LocalDateTime.of(2025, 5, 2, 12, 0, 1);
        var at = time.atZone(java.time.ZoneId.systemDefault()).toInstant();
        assertNull(input.positionAt(work, at));
        String sql = "INSERT INTO tb_device_position (device_id,longitude,latitude,position_time,create_time) VALUES (?,?,?,?,?)";
        for (String x : java.util.List.of("110", "111")) jdbc.update(sql, work.deviceId(), x, "31", time, time);
        jdbc.update(sql, work.deviceId(), "112", "31", time.plusDays(1), time);
        jdbc.update(sql, work.deviceId(), "113", "31", time, time.plusDays(1));
        assertEquals(new VisionObservation.Position(111, 31), input.positionAt(work, at));
        assertNull(input.positionAt(work, at.minusSeconds(1)));
        var disabled = new LoopbackVisionTaskInput("x".repeat(32), null, null,
                new DevicePositionQueryManager(new DevicePositionQueryStore(jdbc)), FixtureBindings.parse(""), "UNKNOWN", null);
        assertNull(disabled.positionAt(work, at));
        for (String x : new String[]{null, "bad", "0", "NaN", "Infinity", "181"}) {
            jdbc.update(sql, work.deviceId(), x, "0", time, time);
            assertNull(input.positionAt(work, at));
        }
        assertEquals(10, jdbc.queryForObject("SELECT COUNT(*) FROM tb_device_position WHERE device_id=?", Integer.class, work.deviceId()));
    }
}
